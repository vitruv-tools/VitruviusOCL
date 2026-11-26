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

package tools.vitruv.dsls.vitruvocl.incremental.analysis;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.ParseTreeProperty;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcorePackage;
import tools.vitruv.dsls.vitruvocl.VitruvOCLParser;
import tools.vitruv.dsls.vitruvocl.introspection.MirrorOperations;
import tools.vitruv.dsls.vitruvocl.model.RegisteredMetamodels;
import tools.vitruv.dsls.vitruvocl.types.Type;
import tools.vitruv.dsls.vitruvocl.types.UnionClasses;

/**
 * Computes the {@link ReadSet} of a type-checked constraint (incremental level 1).
 *
 * <p>The analysis is purely static: it walks the parse tree once and uses the static types the
 * type checker stored in {@code nodeTypes}. It is <em>conservative</em> by construction — whenever
 * a receiver type cannot be determined, the feature name is recorded as read on every class, and
 * whenever an {@code allInstances()} receiver cannot be determined, every structural event counts.
 *
 * <p>Model accesses the evaluator performs and this analysis covers [verified in {@code
 * EvaluationVisitor}]: property navigation (feature resolved by name on the runtime class), context
 * extension ({@code visitClassifierContextCS}), {@code allInstances()} (two call sites), {@code
 * @message} template interpolation of {@code {self.attr}}, correspondence look-ups, {@code @pre}
 * and lifecycle predicates (transaction look-ups).
 */
public final class ReadSetAnalyzer {

  private static final Pattern MESSAGE_SELF_ATTRIBUTE =
      Pattern.compile("\\{self\\.([a-zA-Z_]\\w*)\\}");

  private final ParseTreeProperty<Type> nodeTypes;
  private final Map<String, Set<EClass>> typed = new LinkedHashMap<>();
  private final Set<String> untyped = new LinkedHashSet<>();
  private final Set<EClass> extensionTypes = new LinkedHashSet<>();
  private final Set<EClass> containmentReads = new LinkedHashSet<>();
  private final Set<EClass> reflectiveFeatureReads = new LinkedHashSet<>();
  private final Deque<EClass> contextStack = new ArrayDeque<>();
  private boolean unknownExtension;
  private boolean usesCorrespondence;
  private boolean usesPre;
  private boolean usesLifecycle;
  private boolean isPrePost;
  private boolean hasErrorNodes;
  private boolean readsUnrecordedFeature;
  private final Set<String> messageTemplateReads = new LinkedHashSet<>();

  /**
   * Static types are not trusted for any read if the constraint uses {@code append} (the type
   * checker types its result as the receiver type without checking the argument's conformance,
   * {@code TypeCheckVisitor#visitAppendOp}) or {@code iterate} (accumulator values come from the
   * body). Every read then counts for every class.
   */
  private boolean untrustedTypes;

  private ReadSetAnalyzer(ParseTreeProperty<Type> nodeTypes) {
    this.nodeTypes = nodeTypes;
  }

  /** Analyses a successfully type-checked constraint tree. */
  public static ReadSet analyze(
      VitruvOCLParser.ContextDeclCSContext tree,
      ParseTreeProperty<Type> nodeTypes,
      FeatureIndex features) {
    ReadSetAnalyzer analyzer = new ReadSetAnalyzer(nodeTypes);
    analyzer.untrustedTypes = containsUntrustedTypeProducer(tree);
    analyzer.walk(tree);
    analyzer.checkUnrecordedFeatures(features);
    return new ReadSet(
        analyzer.typed,
        analyzer.untyped,
        analyzer.extensionTypes,
        analyzer.containmentReads,
        analyzer.reflectiveFeatureReads,
        analyzer.unknownExtension,
        analyzer.usesCorrespondence,
        analyzer.usesPre,
        analyzer.usesLifecycle,
        analyzer.isPrePost,
        analyzer.hasErrorNodes,
        analyzer.readsUnrecordedFeature);
  }

  static boolean containsUntrustedTypeProducer(ParseTree node) {
    if (node instanceof VitruvOCLParser.AppendOpContext
        || node instanceof VitruvOCLParser.IterateOpContext) {
      return true;
    }
    for (int i = 0; i < node.getChildCount(); i++) {
      if (containsUntrustedTypeProducer(node.getChild(i))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Vitruvius records no value changes of transient, derived, volatile, unchangeable or container
   * features ({@link FeatureIndex#isUnrecorded}). A container feature changes exactly when its
   * owner is moved, which is a structural event of the owner: such reads add the owner classes as
   * extension types. Any other read of an unrecorded feature (and a reference in a message
   * template, whose text is the referenced object's {@code toString}) forces full evaluation
   * after every transaction.
   */
  private void checkUnrecordedFeatures(FeatureIndex features) {
    for (String name : untyped) {
      checkResolutions(features.resolve(name, null));
    }
    for (Map.Entry<String, Set<EClass>> read : typed.entrySet()) {
      for (EClass staticType : read.getValue()) {
        checkResolutions(features.resolve(read.getKey(), staticType));
      }
    }
    for (String name : messageTemplateReads) {
      for (EClass context : List.copyOf(extensionTypes)) {
        for (FeatureIndex.Resolution r : features.resolve(name, context)) {
          if (r.feature() instanceof EReference) {
            readsUnrecordedFeature = true;
          }
        }
      }
    }
  }

  private void checkResolutions(List<FeatureIndex.Resolution> resolutions) {
    for (FeatureIndex.Resolution r : resolutions) {
      if (FeatureIndex.isContainer(r.feature())) {
        extensionTypes.add(r.owner());
      } else if (FeatureIndex.isUnrecorded(r.feature())) {
        readsUnrecordedFeature = true;
      }
    }
  }

  private void walk(ParseTree node) {
    if (node instanceof VitruvOCLParser.ClassifierContextCSContext ctx) {
      visitContext(ctx);
      return;
    }
    inspect(node);
    for (int i = 0; i < node.getChildCount(); i++) {
      walk(node.getChild(i));
    }
  }

  private void visitContext(VitruvOCLParser.ClassifierContextCSContext ctx) {
    EClass contextClass = elementClass(nodeTypes.get(ctx));
    if (contextClass == null) {
      unknownExtension = true;
    } else if (UnionClasses.isUnion(contextClass)) {
      // a context list {A, B} (#34): reads on self are not attributable to one class, so the
      // constraint is evaluated fully, over the extensions of all members
      extensionTypes.addAll(UnionClasses.members(contextClass));
      hasErrorNodes = true;
    } else {
      extensionTypes.add(contextClass);
    }
    if (!ctx.preCS().isEmpty() || !ctx.postCS().isEmpty()) {
      isPrePost = true;
    }
    contextStack.push(contextClass);
    try {
      for (int i = 0; i < ctx.getChildCount(); i++) {
        walk(ctx.getChild(i));
      }
    } finally {
      contextStack.pop();
    }
  }

  /** Records what a single node reads; children are visited by {@link #walk}. */
  private void inspect(ParseTree node) {
    if (node instanceof VitruvOCLParser.PrimaryWithNavContext ctx) {
      Type baseType = spineType(ctx.base, 3);
      if (baseType == null && ctx.base instanceof VitruvOCLParser.SelfContext) {
        EClass self = contextStack.peek();
        baseType = self == null ? null : Type.metaclassType(self);
      }
      walkChain(baseType, ctx.navigationChainCS(), nodeTypes.get(ctx));
    } else if (node instanceof VitruvOCLParser.PrefixedQualifiedContext ctx) {
      walkChain(nodeTypes.get(ctx), ctx.navigationChainCS(), null);
    } else if (node instanceof VitruvOCLParser.MessageAnnotationContext ctx) {
      recordMessageTemplateReads(ctx);
    } else if (isCorrespondenceNode(node)) {
      usesCorrespondence = true;
    } else if (node instanceof VitruvOCLParser.ClosureOpContext) {
      // closure() applies its body to what the body yields, to any depth: its reads are not
      // bounded by the chain, so the constraint is evaluated fully
      hasErrorNodes = true;
    } else if (isErrorNode(node) && !isMirrorOperation(node)) {
      hasErrorNodes = true;
    }
  }

  /**
   * Walks one navigation chain, tracking the static receiver type of each step.
   *
   * @param chainType the type of the whole navigation expression, or {@code null}; needed because
   *     the evaluator's {@code visitAllInstancesOp} falls back to it when the navigation step has
   *     no stored type
   */
  private void walkChain(
      Type receiver, List<VitruvOCLParser.NavigationChainCSContext> chain, Type chainType) {
    Type current = receiver;
    for (VitruvOCLParser.NavigationChainCSContext nav : chain) {
      if (nav.AT_PRE() != null) {
        usesPre = true;
        continue; // '@pre' does not change the type of the step it follows
      }
      if (nav.metaNavigationCS() != null) {
        current = walkShorthand(nav, nav.metaNavigationCS());
        continue;
      }
      target(current, nav.navigationTargetCS(), nav, chainType);
      current = spineType(nav, 4);
    }
  }

  /**
   * Walks the shorthand {@code x.#e1. … .en#} (#33) like its long form {@code
   * x.introspect().e1. … .en}: the type checker recorded the mirror type for the shorthand node,
   * the type of each step for its node, and the type of the whole step for {@code nav}.
   */
  private Type walkShorthand(
      VitruvOCLParser.NavigationChainCSContext nav, VitruvOCLParser.MetaNavigationCSContext meta) {
    Type current = nodeTypes.get(meta);
    target(current, meta.first, meta.first, null);
    current = nodeTypes.get(meta.first);
    for (VitruvOCLParser.NavigationChainCSContext step : meta.steps) {
      if (step.AT_PRE() != null) {
        usesPre = true;
      } else if (step.navigationTargetCS() != null) {
        target(current, step.navigationTargetCS(), step, null);
      }
      current = nodeTypes.get(step);
    }
    return nodeTypes.get(nav);
  }

  /**
   * Records what one navigation target reads on a receiver of static type {@code current}.
   *
   * @param step the node the type checker recorded the step's type for
   * @param chainType see {@link #walkChain}
   */
  private void target(
      Type current,
      VitruvOCLParser.NavigationTargetCSContext target,
      ParserRuleContext step,
      Type chainType) {
    if (target instanceof VitruvOCLParser.PropertyNavContext prop) {
      recordFeatureRead(prop.propertyAccess().propertyName.getText(), elementClass(current));
    } else if (target instanceof VitruvOCLParser.LifecycleNavContext) {
      usesLifecycle = true;
    } else if (target instanceof VitruvOCLParser.OperationNavContext op
        && isAllInstances(op.operationCall())) {
      recordExtension(elementClass(current), step, chainType);
    } else if (target instanceof VitruvOCLParser.OperationNavContext op
        && op.operationCall() instanceof VitruvOCLParser.UnknownOperationContext unknown
        && isMirrorOperation(unknown)) {
      recordMirrorOperation(unknown.unknownOpCS().opName.getText(), mirroredClass(current));
    }
  }

  /** {@code allInstances()} on {@code type}: the constraint iterates the type's extension. */
  private void recordExtension(EClass type, ParserRuleContext step, Type chainType) {
    if (RegisteredMetamodels.isEcoreClass(type)) {
      return; // metamodel elements (#34): fixed while Reactions run, no dependency (#35)
    }
    if (type == null) {
      unknownExtension = true;
    } else {
      extensionTypes.add(type);
    }
    if (nodeTypes.get(step) == null && chainType != null) {
      EClass evaluatorType = elementClass(chainType);
      if (evaluatorType != null && !RegisteredMetamodels.isEcoreClass(evaluatorType)) {
        extensionTypes.add(evaluatorType);
      }
    }
  }

  /**
   * What a mirror operation (#35) reads on the mirrored elements of class {@code mirrored} ({@code
   * null} if unknown, then on every class): {@code eContainer()}, {@code eContainingFeature()} and
   * {@code eContents()} the containment of those elements, {@code eAllContents()} and {@code
   * eResource()} the containment of any element (descendants, ancestors), {@code eGet(f)} and
   * {@code eIsSet(f)} any feature of those elements (f is only known at runtime). {@code
   * introspect()}, {@code element()} and {@code eClass()} read nothing that can change while
   * Reactions run; the proxy state of {@code eIsProxy()} is not recorded by Vitruvius.
   */
  private void recordMirrorOperation(String name, EClass mirrored) {
    EClass receiver = mirrored == null ? EcorePackage.Literals.EOBJECT : mirrored;
    switch (name) {
      case "eContainer", "eContainingFeature", "eContents" -> containmentReads.add(receiver);
      case "eAllContents", "eResource" -> containmentReads.add(EcorePackage.Literals.EOBJECT);
      case "eGet", "eIsSet" -> reflectiveFeatureReads.add(receiver);
      case "eIsProxy" -> readsUnrecordedFeature = true;
      default -> {
        // introspect(), element(), eClass(): no dependency
      }
    }
  }

  /** Whether {@code node} is a call of a linguistic navigation operation (#31). */
  private static boolean isMirrorOperation(ParseTree node) {
    if (!(node instanceof VitruvOCLParser.UnknownOperationContext unknown)) {
      return false;
    }
    String name = unknown.unknownOpCS().opName.getText();
    return MirrorOperations.INTROSPECT.equals(name)
        || MirrorOperations.ELEMENT.equals(name)
        || MirrorOperations.isWhitelisted(name);
  }

  /** The class of the elements a (collection of) mirror(s) mirrors, or {@code null}. */
  private static EClass mirroredClass(Type type) {
    Type current = type;
    for (int guard = 0; current != null && guard < 8; guard++) {
      if (current.isMirrorType()) {
        return elementClass(current.getMirroredType());
      }
      if (current.isCollection() || current.isSingleton() || current.isOptional()) {
        current = current.getElementType();
      } else {
        return null;
      }
    }
    return null;
  }

  /** The classifier operations, which depend on the extension of their receiver class. */
  private static final java.util.Set<String> CLASSIFIER_OPERATIONS =
      java.util.Set.of("allInstances", "allDirectInstances", "allIndirectInstances");

  static boolean isAllInstances(VitruvOCLParser.OperationCallContext call) {
    // allDirectInstances()/allIndirectInstances() (#34) depend on the same extension
    if (call instanceof VitruvOCLParser.CollectionOperationContext coll) {
      return coll.collectionOpCS() instanceof VitruvOCLParser.AllInstancesOpContext
          || coll.collectionOpCS() instanceof VitruvOCLParser.AllDirectInstancesOpContext
          || coll.collectionOpCS() instanceof VitruvOCLParser.AllIndirectInstancesOpContext;
    }
    if (call instanceof VitruvOCLParser.NoArgOpWithArgsContext noArg) {
      return CLASSIFIER_OPERATIONS.contains(noArg.op.getText());
    }
    if (call instanceof VitruvOCLParser.OpMissingParensContext missing) {
      return CLASSIFIER_OPERATIONS.contains(missing.op.getText());
    }
    return false;
  }

  private void recordFeatureRead(String name, EClass receiverClass) {
    if (RegisteredMetamodels.isEcoreClass(receiverClass)) {
      return; // a feature of a metamodel element: fixed while Reactions run (#35)
    }
    if (receiverClass == null || untrustedTypes) {
      untyped.add(name);
    } else {
      typed.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(receiverClass);
    }
  }

  private void recordMessageTemplateReads(VitruvOCLParser.MessageAnnotationContext ctx) {
    Matcher m = MESSAGE_SELF_ATTRIBUTE.matcher(ctx.message.getText());
    while (m.find()) {
      recordFeatureRead(m.group(1), contextStack.peek());
      messageTemplateReads.add(m.group(1));
    }
  }

  static boolean isCorrespondenceNode(ParseTree node) {
    return node instanceof VitruvOCLParser.CorrespondenceContext
        || node instanceof VitruvOCLParser.SelectCorrespondenceContext
        || node instanceof VitruvOCLParser.RejectCorrespondenceContext
        || node instanceof VitruvOCLParser.ExistsCorrespondenceContext
        || node instanceof VitruvOCLParser.UnknownCorrOpContext
        || node instanceof VitruvOCLParser.CorrespondenceFilterCSContext;
  }

  static boolean isErrorNode(ParseTree node) {
    return node instanceof VitruvOCLParser.InvalidBinaryOpContext
        || node instanceof VitruvOCLParser.MultiEqualsOpContext
        || node instanceof VitruvOCLParser.SingleEqualsOpContext
        || node instanceof VitruvOCLParser.MessageContext
        || node instanceof VitruvOCLParser.UnknownBinaryOpContext
        || node instanceof VitruvOCLParser.UnknownOperationContext
        || node instanceof VitruvOCLParser.NoArgOpWithArgsContext
        || node instanceof VitruvOCLParser.OpMissingParensContext
        || node instanceof VitruvOCLParser.IteratorMissingBodyContext
        || node instanceof VitruvOCLParser.UnknownFilterOptionContext
        || node instanceof VitruvOCLParser.InvalidFilterArgContext;
  }

  /**
   * The static type stored for {@code node}, or — if none is stored there — for the first typed
   * node reachable by descending only through "spine" nodes that have the same value as their
   * parent (navigation target → operation call → concrete operation; primary expression → self /
   * variable / literal / nested / if / let / collection or type literal). Never descends into
   * argument or body expressions, whose types differ from the node's own.
   */
  private Type spineType(ParserRuleContext node, int depth) {
    return spineType(nodeTypes, node, depth);
  }

  /**
   * Static form of {@link #spineType(ParserRuleContext, int)}, shared with the polarity analysis.
   */
  static Type spineType(ParseTreeProperty<Type> nodeTypes, ParserRuleContext node, int depth) {
    Type type = nodeTypes.get(node);
    if (type != null || depth == 0) {
      return type;
    }
    for (int i = 0; i < node.getChildCount(); i++) {
      if (node.getChild(i) instanceof ParserRuleContext child && isSpine(child)) {
        Type childType = spineType(nodeTypes, child, depth - 1);
        if (childType != null) {
          return childType;
        }
      }
    }
    return null;
  }

  private static boolean isSpine(ParserRuleContext node) {
    return node instanceof VitruvOCLParser.NavigationTargetCSContext
        || node instanceof VitruvOCLParser.OperationCallContext
        || node instanceof VitruvOCLParser.CollectionOpCSContext
        || node instanceof VitruvOCLParser.IteratorOpCSContext
        || node instanceof VitruvOCLParser.StringOpCSContext
        || node instanceof VitruvOCLParser.TypeOpCSContext
        || node instanceof VitruvOCLParser.UnknownOpCSContext
        || node instanceof VitruvOCLParser.SelfExpCSContext
        || node instanceof VitruvOCLParser.VariableExpCSContext
        || node instanceof VitruvOCLParser.LiteralExpCSContext
        || node instanceof VitruvOCLParser.NestedExpCSContext
        || node instanceof VitruvOCLParser.IfExpCSContext
        || node instanceof VitruvOCLParser.LetExpCSContext
        || node instanceof VitruvOCLParser.CollectionLiteralExpCSContext
        || node instanceof VitruvOCLParser.TypeLiteralExpCSContext;
  }

  /** The metaclass a (possibly collection/singleton/optional) type ranges over, or {@code null}. */
  static EClass elementClass(Type type) {
    Type current = type;
    for (int guard = 0; current != null && guard < 8; guard++) {
      if (current.isMetaclassType()) {
        return current.getEClass();
      }
      if (current.isCollection() || current.isSingleton() || current.isOptional()) {
        current = current.getElementType();
      } else {
        return null;
      }
    }
    return null;
  }
}
