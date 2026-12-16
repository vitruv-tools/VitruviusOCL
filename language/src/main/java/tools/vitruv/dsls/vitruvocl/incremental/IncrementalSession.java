/* ******************************************************************************
 * Copyright (c) 2026 Max Oesterle
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *    Max Oesterle - initial API and implementation
 *******************************************************************************/

package tools.vitruv.dsls.vitruvocl.incremental;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import org.eclipse.emf.ecore.EObject;
import tools.vitruv.change.atomic.EChange;
import tools.vitruv.dsls.vitruvocl.compiler.ConstraintEvaluations;
import tools.vitruv.dsls.vitruvocl.compiler.EvaluationOutcome;
import tools.vitruv.dsls.vitruvocl.evaluator.EvaluationVisitor;
import tools.vitruv.dsls.vitruvocl.incremental.analysis.ConstraintAnalysis;
import tools.vitruv.dsls.vitruvocl.incremental.analysis.FeatureIndex;
import tools.vitruv.dsls.vitruvocl.incremental.analysis.Origin;
import tools.vitruv.dsls.vitruvocl.incremental.analysis.ReadSet;
import tools.vitruv.dsls.vitruvocl.incremental.analysis.RelevancePlan;
import tools.vitruv.dsls.vitruvocl.incremental.delta.CorrespondenceDelta;
import tools.vitruv.dsls.vitruvocl.incremental.delta.EChangeClassifier;
import tools.vitruv.dsls.vitruvocl.incremental.delta.ModelEvent;
import tools.vitruv.dsls.vitruvocl.incremental.delta.TransactionDelta;
import tools.vitruv.dsls.vitruvocl.model.ModelAccess;
import tools.vitruv.dsls.vitruvocl.model.TransactionSource;
import tools.vitruv.dsls.vitruvocl.result.BatchValidationResult;
import tools.vitruv.dsls.vitruvocl.result.ConstraintResult;
import tools.vitruv.dsls.vitruvocl.types.UnionClasses;

/**
 * Stateful incremental evaluation of a fixed list of constraints against one model (VSUM or
 * wrapper).
 *
 * <p>Life cycle: {@link #initialize()} compiles every constraint once and runs a full evaluation
 * (exactly like a batch evaluation without transaction: pre/post blocks are skipped and reported).
 * Afterwards every {@link #onTransaction} call classifies the transaction's changes, re-evaluates
 * the constraints the configured {@link IncrementalLevel} selects (with transaction support, so
 * pre/post blocks are evaluated), updates the {@link ViolationSet} and returns <em>all current</em>
 * violations. With {@link IncrementalConfig#verify()} every result is checked against a full
 * from-scratch evaluation of the same state.
 *
 * <p>A transaction must be passed in after it has been applied to the model (post-state), with its
 * changes in chronological order. Not thread-safe: transactions must be delivered one at a time.
 */
public final class IncrementalSession implements AutoCloseable {

  /**
   * System property that turns off the shared correspondence lookup: evaluations then
   * query the wrapper directly, as before. Read once per session.
   */
  public static final String PROP_NO_SHARED_CORRESPONDENCE_LOOKUP =
      "vitruvocl.incremental.noSharedCorrespondenceLookup";

  private final boolean sharedCorrespondenceLookup =
      !Boolean.getBoolean(PROP_NO_SHARED_CORRESPONDENCE_LOOKUP);

  /** The constraint texts in result order; replaced by {@link #updateConstraints}. */
  private List<String> constraints;

  private List<String> distinctConstraints;
  private final ModelAccess wrapper;
  private final IncrementalConfig config;
  private final Map<String, CompiledConstraint> compiled = new LinkedHashMap<>();
  private final ViolationSet violations = new ViolationSet();
  private final ExecutorService executor;
  private final ReverseIndex reverseIndex;
  private final RelevantInstanceResolver resolver;
  private volatile IncrementalResult latest;
  private TransactionCollector attachedCollector;

  /**
   * Whether correspondence changes are observed at all: a level above 0 and some constraint that is
   * not always evaluated uses {@code ~}. Decided once in {@link #initialize()}.
   */
  private boolean observingCorrespondences;

  /**
   * The correspondence relation after the last processed transaction, or {@code null} if there is
   * no baseline: not observing, the wrapper cannot enumerate correspondences, or the last capture
   * failed. Without a baseline a transaction carries an unknown correspondence delta.
   */
  private CorrespondenceSnapshot correspondenceSnapshot;

  /**
   * The wrapper the current transaction's evaluations use: a {@link SnapshotCorrespondenceWrapper}
   * over the current snapshot if there is one, else the session's wrapper. Rebuilt whenever the
   * snapshot is replaced.
   */
  private ModelAccess evaluationWrapper;

  /**
   * Set while a transaction is being processed and cleared only after it completed (including the
   * oracle check). If processing fails, the transaction's delta is lost; the flag then makes the
   * next transaction re-evaluate every constraint, so that no constraint keeps a stale outcome.
   */
  private boolean forceFullEvaluation;

  private TransactionSource attachedSource;

  /** A rendered result and the outcome it was rendered from. */
  private record Rendered(EvaluationOutcome outcome, ConstraintResult result) {}

  /** The last rendered result per (distinct) constraint; see {@link #render(Set, Set)}. */
  private final Map<String, Rendered> renderedResults = new HashMap<>();

  /**
   * Set by {@link #openAttached}: commits delivered before the initialization finished are covered
   * by it and skipped.
   */
  private boolean coveredByInitialization;

  /**
   * Creates a session; call {@link #initialize()} before the first transaction.
   *
   * @param constraints constraint texts in result order (duplicates are reported as duplicates,
   *     exactly as in a batch evaluation)
   */
  public IncrementalSession(
      List<String> constraints, ModelAccess wrapper, IncrementalConfig config) {
    if (constraints == null || wrapper == null || config == null) {
      throw new IllegalArgumentException("constraints, wrapper and config must not be null");
    }
    this.constraints = List.copyOf(constraints);
    this.distinctConstraints = List.copyOf(new LinkedHashSet<>(constraints));
    this.wrapper = wrapper;
    this.config = config;
    this.executor =
        config.threads() > 1
            ? Executors.newFixedThreadPool(config.threads(), IncrementalSession::workerThread)
            : null;
    this.reverseIndex = new ReverseIndex(wrapper::getAllRootObjects);
    this.resolver = new RelevantInstanceResolver(() -> evaluationWrapper, reverseIndex);
  }

  /**
   * Creates a session and performs its initial evaluation ({@link #initialize()}). If that fails,
   * the session is closed (its worker threads stopped) before the failure is rethrown.
   *
   * @return the initialised session; close it when done
   */
  public static IncrementalSession open(
      List<String> constraints, ModelAccess wrapper, IncrementalConfig config) {
    IncrementalSession session = new IncrementalSession(constraints, wrapper, config);
    try {
      session.initialize();
      return session;
    } catch (RuntimeException | Error e) {
      try {
        session.close();
      } catch (RuntimeException closeFailure) {
        e.addSuppressed(closeFailure);
      }
      throw e;
    }
  }

  /**
   * Opens a session on {@code wrapper} and attaches it to the wrapper's transactions, so that every
   * later commit is processed and reported to {@code onResult} (or {@code onFailure}).
   *
   * <p>The listener is registered <em>before</em> the initial evaluation, so no commit can slip in
   * between the two: a commit delivered before the initialization started is covered by it (it
   * reads the post-state), one delivered while it runs waits for it and is then processed.
   *
   * @return the initialised, attached session; close it to detach
   */
  public static <W extends ModelAccess & TransactionSource> IncrementalSession openAttached(
      List<String> constraints,
      W wrapper,
      IncrementalConfig config,
      Consumer<IncrementalResult> onResult,
      Consumer<RuntimeException> onFailure) {
    IncrementalSession session = new IncrementalSession(constraints, wrapper, config);
    session.coveredByInitialization = true;
    try {
      session.attachTo(wrapper, onResult, onFailure);
      session.initialize();
      return session;
    } catch (RuntimeException | Error e) {
      try {
        session.close();
      } catch (RuntimeException closeFailure) {
        e.addSuppressed(closeFailure);
      }
      throw e;
    }
  }

  /**
   * The references the relevance plans step backwards over that have neither containment nor an
   * {@code eOpposite}, i.e. those inverted through the {@link ReverseIndex}.
   */
  private Set<org.eclipse.emf.ecore.EReference> reverseIndexedReferences() {
    Set<org.eclipse.emf.ecore.EReference> references = new LinkedHashSet<>();
    for (CompiledConstraint constraint : compiled.values()) {
      ConstraintAnalysis analysis = constraint.analysis();
      RelevancePlan plan = analysis == null ? null : analysis.relevancePlan();
      if (plan == null) {
        continue;
      }
      List<Origin> origins = new ArrayList<>();
      plan.reads().forEach(read -> origins.add(read.origin()));
      plan.correspondenceReads()
          .forEach(
              read -> {
                origins.add(read.left());
                origins.add(read.right());
              });
      for (Origin origin : origins) {
        if (origin == null || origin.steps() == null) {
          continue;
        }
        for (org.eclipse.emf.ecore.EReference step : origin.steps()) {
          if (!step.isContainment() && step.getEOpposite() == null) {
            references.add(step);
          }
        }
      }
    }
    return references;
  }

  /**
   * Requests the instances of the types of all constraints in one call, so that the initial full
   * evaluation needs one traversal instead of one per newly requested type.
   */
  private void prefetchInstances(ModelAccess view) {
    Set<org.eclipse.emf.ecore.EClass> types = new LinkedHashSet<>();
    for (CompiledConstraint constraint : compiled.values()) {
      types.addAll(constraint.requestedTypes());
    }
    if (types.size() > 1) {
      try {
        view.getAllInstances(types);
      } catch (RuntimeException e) {
        // only an optimization: the evaluation reports the failure where it matters
      }
    }
  }

  /** Daemon worker, so that a session that is never closed cannot keep the JVM alive. */
  private static Thread workerThread(Runnable task) {
    Thread thread = new Thread(task, "vitruvocl-incremental-worker");
    thread.setDaemon(true);
    return thread;
  }

  /** The configuration this session runs with. */
  public IncrementalConfig config() {
    return config;
  }

  /** The most recent result, or {@code null} before {@link #initialize()}. */
  public IncrementalResult latestResult() {
    return latest;
  }

  /** Compiles all constraints and performs the initial full evaluation. */
  public synchronized IncrementalResult initialize() {
    final IncrementalStats.Builder stats =
        new IncrementalStats.Builder().constraints(distinctConstraints.size());
    FeatureIndex features = FeatureIndex.forWrapper(wrapper);
    for (String constraint : distinctConstraints) {
      compiled.put(constraint, CompiledConstraint.compile(constraint, wrapper, features));
    }
    reverseIndex.declare(reverseIndexedReferences());
    observingCorrespondences = observesCorrespondences();
    correspondenceSnapshot = observingCorrespondences ? captureCorrespondences() : null;
    evaluationWrapper = viewOf(correspondenceSnapshot);
    List<EvaluationOutcome> outcomes =
        wrapper.batch(
            batchView -> {
              // the initial full evaluation reads through the batch's caching view
              ModelAccess view = viewOf(correspondenceSnapshot, batchView);
              prefetchInstances(view);
              return evaluateAll(
                  distinctConstraints, c -> compiled.get(c).evaluate(view, List.of(), false, null));
            });
    for (int i = 0; i < distinctConstraints.size(); i++) {
      violations.replaceAll(distinctConstraints.get(i), outcomes.get(i));
      stats.evaluated(true, outcomes.get(i).evaluatedInstances());
    }
    if (config.verify()) {
      verify(List.of(), false);
    }
    latest = new IncrementalResult(render(), stats.build());
    return latest;
  }

  /**
   * Replaces the session's constraints, e.g. after constraints were added, edited or deleted. Only
   * the constraint texts that are new to the session are compiled and evaluated (fully, on the
   * current state); every unchanged text keeps its compiled form and its current violations, also
   * those found incrementally since the last full evaluation; removed texts are dropped. An edited
   * constraint is a new text. Correspondence observation is started or stopped as the new set
   * requires.
   *
   * @param newConstraints constraint texts in result order (duplicates are reported as duplicates,
   *     as in a batch evaluation)
   * @return all current violations; only the new constraints count as evaluated, the others as
   *     skipped
   * @throws IllegalStateException if the session is not initialised
   */
  public synchronized IncrementalResult updateConstraints(List<String> newConstraints) {
    if (newConstraints == null) {
      throw new IllegalArgumentException("constraints must not be null");
    }
    if (latest == null) {
      throw new IllegalStateException("initialize() must be called before updateConstraints()");
    }
    List<String> distinct = List.copyOf(new LinkedHashSet<>(newConstraints));
    Set<String> kept = new HashSet<>(distinct);
    for (String old : distinctConstraints) {
      if (!kept.contains(old)) {
        compiled.remove(old);
        violations.remove(old);
        renderedResults.remove(old);
      }
    }
    List<String> added = distinct.stream().filter(c -> !compiled.containsKey(c)).toList();
    FeatureIndex features = added.isEmpty() ? null : FeatureIndex.forWrapper(wrapper);
    for (String constraint : added) {
      compiled.put(constraint, CompiledConstraint.compile(constraint, wrapper, features));
    }
    reverseIndex.declare(reverseIndexedReferences());
    updateCorrespondenceObservation();
    constraints = List.copyOf(newConstraints);
    distinctConstraints = distinct;

    IncrementalStats.Builder stats = new IncrementalStats.Builder().constraints(distinct.size());
    List<EvaluationOutcome> outcomes =
        added.isEmpty()
            ? List.of()
            : wrapper.batch(
                batchView -> {
                  ModelAccess view = viewOf(correspondenceSnapshot, batchView);
                  return evaluateAll(
                      added, c -> compiled.get(c).evaluate(view, List.of(), false, null));
                });
    for (int i = 0; i < added.size(); i++) {
      violations.replaceAll(added.get(i), outcomes.get(i));
      stats.evaluated(true, outcomes.get(i).evaluatedInstances());
    }
    for (int i = added.size(); i < distinct.size(); i++) {
      stats.skipped();
    }
    if (config.verify()) {
      verify(List.of(), false);
    }
    latest =
        new IncrementalResult(
            render(new HashSet<>(added), Collections.newSetFromMap(new IdentityHashMap<>())),
            stats.build());
    return latest;
  }

  /**
   * Starts observing correspondences with the current relation as baseline if the constraints now
   * need it, and stops (dropping the snapshot) if they no longer do.
   */
  private void updateCorrespondenceObservation() {
    boolean observe = observesCorrespondences();
    if (observe && !observingCorrespondences) {
      correspondenceSnapshot = captureCorrespondences();
    } else if (!observe) {
      correspondenceSnapshot = null;
    }
    observingCorrespondences = observe;
    evaluationWrapper = viewOf(correspondenceSnapshot);
  }

  /**
   * The compiled form of {@code constraint}; for tests, which check that unchanged constraints are
   * not compiled again.
   *
   * @throws IllegalArgumentException if the session has no such constraint
   */
  synchronized CompiledConstraint compiledConstraint(String constraint) {
    CompiledConstraint result = compiled.get(constraint);
    if (result == null) {
      throw new IllegalArgumentException("Unknown constraint: " + constraint);
    }
    return result;
  }

  /**
   * Processes one transaction that has already been applied to the model.
   *
   * @param changes the transaction's atomic changes in chronological order (for a Vitruvius
   *     propagation: per propagated change, the original change followed by its consequential
   *     changes)
   * @return all current violations and what was re-evaluated
   * @throws IncrementalMismatchException in oracle mode, if the result differs from a full
   *     evaluation
   */
  public synchronized IncrementalResult onTransaction(List<EChange<EObject>> changes) {
    if (latest == null) {
      throw new IllegalStateException("initialize() must be called before onTransaction()");
    }
    List<EChange<EObject>> transaction = changes == null ? List.of() : List.copyOf(changes);
    boolean recovering = forceFullEvaluation;
    forceFullEvaluation = true;
    TransactionDelta delta =
        EChangeClassifier.classify(transaction).withCorrespondenceDelta(observeCorrespondences());
    IncrementalStats.Builder stats =
        new IncrementalStats.Builder().constraints(distinctConstraints.size());

    if (config.level().atLeast(IncrementalLevel.RELEVANT_INSTANCES)) {
      reverseIndex.apply(delta);
    }

    List<String> selected = new ArrayList<>();
    List<Boolean> forced = new ArrayList<>();
    Map<String, RelevantInstanceResolver.Relevance> relevance = new LinkedHashMap<>();
    for (String constraint : distinctConstraints) {
      ConstraintAnalysis.Decision decision =
          recovering ? ConstraintAnalysis.Decision.EVALUATE_ALWAYS : decide(constraint, delta);
      if (decision.evaluate()) {
        selected.add(constraint);
        forced.add(decision.forced());
        relevance.put(constraint, relevance(constraint, decision, delta));
      } else {
        stats.skipped();
      }
    }

    // the selected constraints read the same post-state: one batch view shares the extensions
    List<EvaluationOutcome> outcomes =
        wrapper.batch(
            batchView -> {
              ModelAccess view = viewOf(correspondenceSnapshot, batchView);
              return evaluateAll(
                  selected, c -> evaluateSelected(c, relevance.get(c), transaction, view));
            });
    for (int i = 0; i < selected.size(); i++) {
      String constraint = selected.get(i);
      RelevantInstanceResolver.Relevance r = relevance.get(constraint);
      EvaluationOutcome outcome = outcomes.get(i);
      if (r.classEvent()) {
        violations.replaceAll(constraint, outcome);
        if (config.level().atLeast(IncrementalLevel.RELEVANT_INSTANCES) && !forced.get(i)) {
          stats.classEventFallback();
        }
      } else if (outcome.failed()) {
        // a partial evaluation failed: fall back to a full evaluation of the constraint
        EvaluationOutcome full =
            compiled.get(constraint).evaluate(evaluationWrapper, transaction, true, null);
        violations.replaceAll(constraint, full);
        outcome = full;
      } else {
        violations.replaceInstances(constraint, r.relevant(), r.removed(), outcome);
        stats.partial();
      }
      stats.evaluated(forced.get(i), outcome.evaluatedInstances());
    }

    if (config.verify()) {
      verify(transaction, true);
    }
    BatchValidationResult rendered =
        delta.hasUnknownChanges() || recovering
            ? render()
            : render(new HashSet<>(selected), touchedObjects(delta));
    forceFullEvaluation = false; // only now: a failed render recovers with a full one
    latest = new IncrementalResult(rendered, stats.build());
    return latest;
  }

  /**
   * Whether correspondence changes are worth observing: some constraint uses {@code ~} and is not
   * evaluated after every transaction anyway.
   */
  private boolean observesCorrespondences() {
    if (config.level() == IncrementalLevel.FULL) {
      return false;
    }
    for (CompiledConstraint constraint : compiled.values()) {
      ConstraintAnalysis analysis = constraint.analysis();
      ReadSet readSet = analysis == null ? null : analysis.readSet();
      if (readSet != null && readSet.usesCorrespondence() && !readSet.requiresFullEvaluation()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Diffs the correspondence relation against the previous transaction's. The snapshot is replaced
   * before evaluation, so a failure later in the transaction cannot leave it stale; the recovery
   * flag then re-evaluates everything once. Without a baseline (see {@link
   * #correspondenceSnapshot}) the delta is unknown and the current relation becomes the new
   * baseline.
   */
  private CorrespondenceDelta observeCorrespondences() {
    if (!observingCorrespondences) {
      return CorrespondenceDelta.unknown();
    }
    CorrespondenceSnapshot previous = correspondenceSnapshot;
    CorrespondenceSnapshot current = captureCorrespondences();
    correspondenceSnapshot = current;
    evaluationWrapper = viewOf(current);
    return previous == null || current == null
        ? CorrespondenceDelta.unknown()
        : previous.diff(current);
  }

  /** The evaluation view for {@code snapshot}: answers correspondence queries from it. */
  private ModelAccess viewOf(CorrespondenceSnapshot snapshot) {
    return viewOf(snapshot, wrapper);
  }

  /** {@link #viewOf(CorrespondenceSnapshot)} on top of {@code base} instead of the wrapper. */
  private ModelAccess viewOf(CorrespondenceSnapshot snapshot, ModelAccess base) {
    // The snapshot answers correspondenceHasTag as the two-way tagged lookup, which is only the
    // wrapper's own answer under that contract.
    return snapshot == null
            || !sharedCorrespondenceLookup
            || !wrapper.hasTaggedCorrespondenceLookup()
        ? base
        : new SnapshotCorrespondenceWrapper(base, snapshot);
  }

  /**
   * Captures the correspondence relation; {@code null} if the wrapper cannot enumerate it or a
   * lookup fails, so that a broken correspondence model degrades to the conservative handling of
   * {@code ~} instead of failing every transaction.
   */
  private CorrespondenceSnapshot captureCorrespondences() {
    try {
      return CorrespondenceSnapshot.capture(wrapper).orElse(null);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private ConstraintAnalysis.Decision decide(String constraint, TransactionDelta delta) {
    if (config.level() == IncrementalLevel.FULL) {
      return ConstraintAnalysis.Decision.EVALUATE_ALWAYS;
    }
    ConstraintAnalysis analysis = compiled.get(constraint).analysis();
    boolean idiom = useCorrespondenceIdiom();
    if (config.level().atLeast(IncrementalLevel.POLARITY)) {
      return analysis.decideByPolarity(delta, violations.hasViolationsOrFailure(constraint), idiom);
    }
    return analysis.decideByReadSet(delta, idiom);
  }

  private boolean useCorrespondenceIdiom() {
    return config.correspondenceIdiom()
        && config.level().atLeast(IncrementalLevel.RELEVANT_INSTANCES);
  }

  /**
   * Level 3: which instances of an evaluated constraint to re-evaluate. Forced decisions, failed
   * previous evaluations, unclassifiable changes and lower levels re-evaluate the whole extension.
   */
  private RelevantInstanceResolver.Relevance relevance(
      String constraint, ConstraintAnalysis.Decision decision, TransactionDelta delta) {
    ConstraintAnalysis analysis = compiled.get(constraint).analysis();
    if (!config.level().atLeast(IncrementalLevel.RELEVANT_INSTANCES)
        || decision.forced()
        || analysis.relevancePlan() == null
        || violations.lastEvaluationFailed(constraint)) {
      return RelevantInstanceResolver.Relevance.fullExtension();
    }
    // Polarity may only filter events while the constraint has no violation (level 2 rule).
    boolean usePolarity = !violations.hasViolationsOrFailure(constraint);
    return resolver.resolve(
        analysis.relevancePlan(),
        delta,
        usePolarity ? analysis.pseSet() : null,
        useCorrespondenceIdiom());
  }

  private EvaluationOutcome evaluateSelected(
      String constraint,
      RelevantInstanceResolver.Relevance relevance,
      List<EChange<EObject>> tx,
      ModelAccess view) {
    if (relevance.classEvent()) {
      return compiled.get(constraint).evaluate(view, tx, true, null);
    }
    List<EObject> instances = List.copyOf(relevance.relevant());
    return compiled
        .get(constraint)
        .evaluate(
            view,
            tx,
            true,
            ctx -> {
              org.eclipse.emf.ecore.EClass type = compiled.get(constraint).contextClass(ctx);
              return type == null
                  ? List.of()
                  : instances.stream()
                      // a context list {A, B} (#34) covers the instances of every member
                      .filter(
                          o ->
                              UnionClasses.members(type).stream()
                                  .anyMatch(m -> TransactionDelta.conforms(o.eClass(), m)))
                      .toList();
            });
  }

  /**
   * Registers this session as change-propagation listener on {@code source}: after every {@code
   * finishedChangePropagation} the transaction is processed and the result handed to {@code
   * onResult}. Failures (including oracle mismatches) are handed to {@code onFailure} instead of
   * being thrown into the propagation.
   */
  public void attachTo(
      TransactionSource source,
      Consumer<IncrementalResult> onResult,
      Consumer<RuntimeException> onFailure) {
    if (attachedCollector != null) {
      throw new IllegalStateException("Session is already attached to a VSUM");
    }
    attachedCollector = new TransactionCollector(this::onAttachedTransaction, onResult, onFailure);
    attachedSource = source;
    source.addTransactionListener(attachedCollector);
  }

  /**
   * Processes a commit delivered by the attached transaction source; {@code null} (nothing to
   * report) if the session is not initialized yet, since the initialization then reads the commit's
   * post-state.
   */
  private synchronized IncrementalResult onAttachedTransaction(List<EChange<EObject>> changes) {
    if (latest == null && coveredByInitialization) {
      return null;
    }
    return onTransaction(changes); // fails as before if attachTo was used without initialize()
  }

  /** Removes the listener registered by {@link #attachTo}, if any, and stops worker threads. */
  @Override
  public synchronized void close() { // waits for a transaction in progress
    if (attachedCollector != null) {
      attachedSource.removeTransactionListener(attachedCollector);
      attachedCollector = null;
      attachedSource = null;
    }
    if (executor != null) {
      executor.shutdown();
    }
  }

  private void verify(List<EChange<EObject>> transaction, boolean transactionSupported) {
    StringBuilder diffs = new StringBuilder();
    for (String constraint : distinctConstraints) {
      EvaluationOutcome full =
          ConstraintEvaluations.evaluateFresh(
              constraint, wrapper, transaction, transactionSupported);
      String diff =
          OracleVerifier.diff(
              constraint,
              violations.currentOutcome(constraint),
              full,
              violations.preservesEvaluationOrder(constraint));
      if (diff != null) {
        diffs.append(diff);
      }
    }
    if (!diffs.isEmpty()) {
      throw new IncrementalMismatchException(
          "Incremental evaluation (level "
              + config.level().number()
              + ") differs from full evaluation:\n"
              + diffs);
    }
  }

  private BatchValidationResult render() {
    renderedResults.clear();
    return render(Set.of(), Collections.newSetFromMap(new IdentityHashMap<>()));
  }

  /**
   * Renders the current results, reusing the previous result of every constraint whose outcome is
   * the one it was rendered from, that was not re-evaluated ({@code reEvaluated}) and none of whose
   * violations describes an object in {@code touched}: a result depends only on the outcome and on
   * the current attributes and resource of the violating objects (labels and source files are read
   * at render time). Not observed: a label attribute derived from other objects, and a model
   * file renamed without a change event; such results stay as rendered until re-rendered.
   */
  private BatchValidationResult render(Set<String> reEvaluated, Set<EObject> touched) {
    List<ConstraintResult> results = new ArrayList<>(constraints.size());
    Set<String> seen = new LinkedHashSet<>();
    for (String constraint : constraints) {
      if (!seen.add(constraint)) {
        results.add(ConstraintEvaluations.duplicateResult(constraint));
        continue;
      }
      EvaluationOutcome outcome = violations.currentOutcome(constraint);
      Rendered cached = renderedResults.get(constraint);
      if (cached == null
          || cached.outcome() != outcome
          || reEvaluated.contains(constraint)
          || describesAny(outcome, touched)) {
        cached =
            new Rendered(
                outcome, ConstraintEvaluations.render(constraint, wrapper, List.of(), outcome));
        renderedResults.put(constraint, cached);
      }
      results.add(cached.result());
    }
    return new BatchValidationResult(results);
  }

  private static boolean describesAny(EvaluationOutcome outcome, Set<EObject> objects) {
    if (objects.isEmpty()) {
      return false;
    }
    for (EvaluationVisitor.ViolationRecord record : outcome.records()) {
      if (record.instance() != null && objects.contains(record.instance())) {
        return true;
      }
    }
    return false;
  }

  /** Every object a transaction's events changed, added, removed or moved (identity set). */
  private static Set<EObject> touchedObjects(TransactionDelta delta) {
    Set<EObject> touched = Collections.newSetFromMap(new IdentityHashMap<>());
    for (ModelEvent event : delta.events()) {
      addIfObject(event.object(), touched);
      addIfObject(event.oldValue(), touched);
      addIfObject(event.newValue(), touched);
    }
    touched.addAll(delta.structurallyInsertedObjects());
    touched.addAll(delta.structurallyRemovedObjects());
    return touched;
  }

  private static void addIfObject(Object value, Set<EObject> sink) {
    if (value instanceof EObject object) {
      sink.add(object);
    }
  }

  /** Evaluates {@code selected} sequentially or on the session's pool; results in input order. */
  private List<EvaluationOutcome> evaluateAll(
      List<String> selected, java.util.function.Function<String, EvaluationOutcome> task) {
    if (executor == null || selected.size() < 2) {
      return selected.stream().map(task).toList();
    }
    List<Future<EvaluationOutcome>> futures = new ArrayList<>(selected.size());
    for (String constraint : selected) {
      futures.add(executor.submit(() -> task.apply(constraint)));
    }
    List<EvaluationOutcome> results = new ArrayList<>(selected.size());
    for (Future<EvaluationOutcome> future : futures) {
      try {
        results.add(future.get());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while evaluating constraints", e);
      } catch (ExecutionException e) {
        throw new IllegalStateException(
            "Constraint evaluation failed: " + e.getCause(), e.getCause());
      }
    }
    return results;
  }
}
