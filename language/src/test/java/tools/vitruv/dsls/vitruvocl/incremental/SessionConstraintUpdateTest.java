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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.function.Consumer;
import org.eclipse.emf.ecore.EObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.vitruv.change.atomic.EChange;
import tools.vitruv.dsls.vitruvocl.incremental.support.EdgeFixture;
import tools.vitruv.dsls.vitruvocl.result.ConstraintResult;

/**
 * Changing the constraints of a running session ({@link IncrementalSession#updateConstraints}):
 * only new or changed constraint texts are compiled and evaluated, unchanged ones keep their
 * compiled form and their current violations, removed ones are dropped. Every session runs in
 * oracle mode, so each result is checked against a full evaluation.
 */
class SessionConstraintUpdateTest {

  private static final String VALUE = "context edge::Item inv: self.value >= 0";
  private static final String LABEL = "context edge::Other inv: self.label != \"z\"";
  private static final String LABEL_CHANGED = "context edge::Other inv: self.label != \"x\"";
  private static final String ITEMS = "context edge::Root inv: self.items.size() <= 3";
  private static final String CORR =
      "context edge::Item inv: edge::Other.allInstances().select(~).size() <= 1";

  private static IncrementalSession open(EdgeFixture fx, IncrementalLevel level, String... cs) {
    return IncrementalSession.open(
        List.of(cs), fx.model().wrapper(), IncrementalConfig.of(level).withVerify(true));
  }

  private static List<String> texts(IncrementalResult result) {
    return result.result().getResults().stream().map(ConstraintResult::getConstraint).toList();
  }

  private static IncrementalResult transaction(
      IncrementalSession session, EdgeFixture fx, Consumer<EdgeFixture> edit) {
    List<EChange<EObject>> tx = fx.model().record(() -> edit.accept(fx));
    return session.onTransaction(tx);
  }

  private static void set(EObject o, String feature, Object value) {
    o.eSet(EdgeFixture.feature(o, feature), value);
  }

  @ParameterizedTest
  @EnumSource(
      value = IncrementalLevel.class,
      names = {"FULL", "READ_SET", "POLARITY", "RELEVANT_INSTANCES"})
  void onlyTheChangedConstraintIsCompiledAndEvaluated(IncrementalLevel level) {
    EdgeFixture fx = EdgeFixture.create();
    try (IncrementalSession session = open(fx, level, VALUE, LABEL)) {
      CompiledConstraint value = session.compiledConstraint(VALUE);
      CompiledConstraint label = session.compiledConstraint(LABEL);

      IncrementalResult result = session.updateConstraints(List.of(VALUE, LABEL_CHANGED));

      assertSame(value, session.compiledConstraint(VALUE), "unchanged: not compiled again");
      assertNotSame(label, session.compiledConstraint(LABEL_CHANGED));
      assertEquals(1, result.stats().constraintsEvaluated(), result.stats().toString());
      assertEquals(1, result.stats().constraintsSkipped(), result.stats().toString());
      assertEquals(List.of(VALUE, LABEL_CHANGED), texts(result));
      // the Other labelled "x" violates the changed constraint
      assertFalse(result.result().getResults().get(1).isSatisfied());
    }
  }

  @Test
  void removedConstraintIsDroppedAndAddedConstraintIsEvaluated() {
    EdgeFixture fx = EdgeFixture.create();
    try (IncrementalSession session = open(fx, IncrementalLevel.RELEVANT_INSTANCES, VALUE, LABEL)) {
      IncrementalResult result = session.updateConstraints(List.of(ITEMS, VALUE));

      assertEquals(List.of(ITEMS, VALUE), texts(result));
      assertEquals(1, result.stats().constraintsEvaluated(), result.stats().toString());
      assertThrows(IllegalArgumentException.class, () -> session.compiledConstraint(LABEL));
      assertTrue(result.result().getResults().get(0).isSatisfied());
    }
  }

  @Test
  void laterTransactionsAreDecidedWithTheNewConstraints() {
    EdgeFixture fx = EdgeFixture.create();
    try (IncrementalSession session = open(fx, IncrementalLevel.RELEVANT_INSTANCES, VALUE)) {
      session.updateConstraints(List.of(VALUE, LABEL));

      // a label change touches only the added constraint
      IncrementalResult result = transaction(session, fx, f -> set(f.find("y"), "label", "z"));

      assertEquals(1, result.stats().constraintsEvaluated(), result.stats().toString());
      assertEquals(1, result.stats().constraintsSkipped(), result.stats().toString());
      assertFalse(result.result().getResults().get(1).isSatisfied());
    }
  }

  @Test
  void unchangedConstraintKeepsItsViolationsFromEarlierTransactions() {
    EdgeFixture fx = EdgeFixture.create();
    try (IncrementalSession session = open(fx, IncrementalLevel.RELEVANT_INSTANCES, VALUE)) {
      transaction(session, fx, f -> set(f.find("a1"), "value", -1));

      IncrementalResult result = session.updateConstraints(List.of(LABEL, VALUE));

      // only the added LABEL is evaluated; VALUE keeps the state of the last transaction
      assertEquals(1, result.stats().constraintsEvaluated(), result.stats().toString());
      assertFalse(result.result().getResults().get(1).isSatisfied(), "a1 still violates VALUE");
    }
  }

  @Test
  void duplicatesAreReportedAsInABatch() {
    EdgeFixture fx = EdgeFixture.create();
    try (IncrementalSession session = open(fx, IncrementalLevel.READ_SET, VALUE)) {
      IncrementalResult result = session.updateConstraints(List.of(VALUE, VALUE));

      assertEquals(2, result.result().getResults().size());
      assertEquals(0, result.stats().constraintsEvaluated());
      ConstraintResult duplicate = result.result().getResults().get(1);
      assertFalse(duplicate.isSatisfied(), "the duplicate is reported");
      assertTrue(duplicate.hasWarnings(), duplicate.toString());
    }
  }

  @Test
  void aConstraintUsingCorrespondencesStartsTheirObservation() {
    EdgeFixture fx = EdgeFixture.create();
    try (IncrementalSession session = open(fx, IncrementalLevel.RELEVANT_INSTANCES, VALUE)) {
      session.updateConstraints(List.of(VALUE, CORR));

      // verified against a full evaluation; the correspondence constraint is decided correctly
      IncrementalResult result =
          transaction(
              session,
              fx,
              f -> EdgeFixture.list(f.root(2), "others").add(EdgeFixture.create("Other")));

      assertEquals(2, result.result().getResults().size());
    }
  }

  @Test
  void updateBeforeInitializeFails() {
    EdgeFixture fx = EdgeFixture.create();
    IncrementalConfig config = IncrementalConfig.of(IncrementalLevel.READ_SET);
    try (IncrementalSession session =
        new IncrementalSession(List.of(VALUE), fx.model().wrapper(), config)) {
      List<String> constraints = List.of(LABEL);
      assertThrows(IllegalStateException.class, () -> session.updateConstraints(constraints));
    }
  }
}
