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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EcorePackage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.vitruv.dsls.vitruvocl.incremental.analysis.ReadSet;
import tools.vitruv.dsls.vitruvocl.incremental.support.EdgeFixture;

/** Unit tests of the static read-set analysis (level 1) on the {@code edge} metamodel. */
class ReadSetAnalyzerTest {

  private static final EdgeFixture FX = EdgeFixture.create();

  private static ReadSet readSet(String constraint) {
    CompiledConstraint compiled = CompiledConstraint.compile(constraint, FX.model().wrapper());
    assertTrue(compiled.isCompiled(), "must compile: " + constraint);
    return compiled.analysis().readSet();
  }

  private static EClass cls(String name) {
    return (EClass) EdgeFixture.PACKAGE.getEClassifier(name);
  }

  @Test
  void contextTypeAndSelfFeature() {
    ReadSet rs = readSet("context edge::Item inv: self.value >= 0");
    assertEquals(Set.of(cls("Item")), rs.extensionTypes());
    assertEquals(Set.of(cls("Item")), rs.typedFeatureReads().get("value"));
    assertTrue(rs.untypedFeatureReads().isEmpty());
    assertFalse(rs.requiresFullEvaluation());
  }

  @Test
  void navigationChainUsesStaticReceiverTypes() {
    ReadSet rs =
        readSet("context edge::Root inv: self.items.select(i | i.next.value > 0).size() >= 0");
    assertEquals(Set.of(cls("Root")), rs.typedFeatureReads().get("items"));
    assertEquals(Set.of(cls("Item")), rs.typedFeatureReads().get("next"));
    assertEquals(Set.of(cls("Item")), rs.typedFeatureReads().get("value"));
  }

  @Test
  void castTargetTypeIsTheReceiverOfTheFollowingFeature() {
    ReadSet rs = readSet("context edge::Item inv: self.oclAsType(edge::SubA).extra >= 0");
    assertEquals(Set.of(cls("SubA")), rs.typedFeatureReads().get("extra"));
  }

  @Test
  void allInstancesTypeIsAnExtensionType() {
    ReadSet rs = readSet("context edge::Root inv: edge::Other.allInstances().size() >= 0");
    assertEquals(Set.of(cls("Root"), cls("Other")), rs.extensionTypes());
  }

  @Test
  void messageTemplateAttributesAreRead() {
    ReadSet rs = readSet("context edge::Item inv: @message \"{self.name}\" self.value >= 0");
    assertEquals(Set.of(cls("Item")), rs.typedFeatureReads().get("name"));
  }

  @Test
  void flagsForTransactionDependentConstructs() {
    assertTrue(readSet("context edge::Item post: self.value >= self.value@pre").usesPre());
    assertTrue(readSet("context edge::Item post: self.OCLisNew").usesLifecycle());
    assertTrue(readSet("context edge::Item post: self.value >= 0").isPrePost());
    assertTrue(
        readSet("context edge::Item inv: edge::Other.allInstances().select(~).size() >= 0")
            .usesCorrespondence());
  }

  @Test
  void transientFeatureForcesFullEvaluation() {
    ReadSet rs = readSet("context edge::Item inv: self.cache >= 0");
    assertTrue(rs.readsUnrecordedFeature());
    assertTrue(rs.requiresFullEvaluation());
  }

  @Test
  void containerFeatureMakesTheOwnerClassAnExtensionType() {
    ReadSet rs = readSet("context edge::Root inv: self.items.forAll(i | i.owner.tags.size() <= 2)");
    assertFalse(rs.readsUnrecordedFeature());
    assertTrue(rs.extensionTypes().contains(cls("Item")), rs.extensionTypes().toString());
  }

  @Test
  void appendMakesAllReadsUntyped() {
    ReadSet rs =
        readSet(
            "context edge::Root inv: self.items.append(self.items.first()).forAll(x | x.value >="
                + " 0)");
    assertTrue(rs.typedFeatureReads().isEmpty(), rs.typedFeatureReads().toString());
    assertTrue(rs.untypedFeatureReads().contains("value"));
  }

  @Test
  void referenceInMessageTemplateForcesFullEvaluation() {
    assertTrue(
        readSet("context edge::Item inv: @message \"{self.next}\" self.value >= 0")
            .requiresFullEvaluation());
    assertFalse(
        readSet("context edge::Item inv: @message \"{self.name}\" self.value >= 0")
            .requiresFullEvaluation());
  }

  /**
   * Linguistic navigation (#35): the containment operations read the containment of their
   * receiver class ({@code eAllContents()} and {@code eResource()} of any class); the shorthand
   * {@code #…#} reads like its long form. The constraint is not forced to a full evaluation.
   */
  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiterString = "=>",
      textBlock =
          """
          context edge::Item inv: self.introspect().eContainer().notEmpty()            => Item
          context edge::Item inv: self.introspect().eContainingFeature().notEmpty()    => Item
          context edge::Root inv: self.introspect().eContents().size() >= 0            => Root
          context edge::Root inv: self.introspect().eContents().element().isEmpty()    => Root
          context edge::Root inv: self.introspect().eAllContents().size() >= 0         => EObject
          context edge::Item inv: self.introspect().eResource().notEmpty()             => EObject
          context edge::Item inv: self.#eContainer()#.isEmpty() or true                => Item
          context edge::Root inv: self.#eContents().any(m | m.eClass().abstract)#.isEmpty() => Root
          context edge::Root inv: self.items.#eContainer()#.size() >= 0                => Item
          """)
  void containmentOperationsReadTheContainment(String constraint, String className) {
    ReadSet rs = readSet(constraint);
    EClass expected =
        "EObject".equals(className) ? EcorePackage.Literals.EOBJECT : cls(className);
    assertFalse(rs.requiresFullEvaluation(), constraint);
    assertEquals(Set.of(expected), rs.containmentReads(), constraint);
    assertTrue(rs.reflectiveFeatureReads().isEmpty(), constraint);
  }

  /** eGet(f)/eIsSet(f) read any feature of the receiver class: f is only known at runtime. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "context edge::Other inv: self.introspect().eGet(edge::Other.eStructuralFeatures.first())"
            + ".size() <= 1",
        "context edge::Other inv: self.#eIsSet(edge::Other.eStructuralFeatures.first())# or true"
      })
  void reflectiveOperationsReadEveryFeatureOfTheReceiverClass(String constraint) {
    ReadSet rs = readSet(constraint);
    assertFalse(rs.requiresFullEvaluation(), constraint);
    assertEquals(Set.of(cls("Other")), rs.reflectiveFeatureReads(), constraint);
    assertTrue(rs.containmentReads().isEmpty(), constraint);
  }

  /**
   * eClass() and the navigation on Ecore objects read the registered metamodels, which do not
   * change while Reactions run: no dependency. The model elements reached through element() are
   * read normally.
   */
  @Test
  void metamodelReadsAddNoDependency() {
    ReadSet meta = readSet("context edge::Item inv: self.#eClass().name#.size() > 0");
    assertFalse(meta.requiresFullEvaluation());
    assertTrue(meta.typedFeatureReads().isEmpty(), meta.typedFeatureReads().toString());
    assertTrue(meta.untypedFeatureReads().isEmpty());
    assertTrue(meta.containmentReads().isEmpty());
    assertEquals(Set.of(cls("Item")), meta.extensionTypes());

    ReadSet element =
        readSet(
            "context edge::Item inv: self.#eContainer()#.oclAsType(edge::Root).items.size() >= 0");
    assertEquals(Set.of(cls("Root")), element.typedFeatureReads().get("items"));
  }

  /** eIsProxy() depends on proxy resolution, which the change stream does not record. */
  @Test
  void proxyStateForcesFullEvaluation() {
    assertTrue(
        readSet("context edge::Item inv: not self.introspect().eIsProxy()")
            .requiresFullEvaluation());
  }

  /** allDirectInstances()/allIndirectInstances() (#34) depend on the extension of the class. */
  @Test
  void directAndIndirectInstancesReadTheExtension() {
    ReadSet direct = readSet("context edge::Root inv: edge::SubA.allDirectInstances().size() >= 0");
    ReadSet indirect =
        readSet("context edge::Root inv: edge::Item.allIndirectInstances().size() >= 0");
    assertTrue(direct.extensionTypes().contains(cls("SubA")), direct.extensionTypes().toString());
    assertTrue(indirect.extensionTypes().contains(cls("Item")));
  }

  /** A context list {A, B} (#34) is evaluated fully, over the extensions of its members. */
  @Test
  void contextListForcesFullEvaluation() {
    ReadSet rs = readSet("context {edge::SubA, edge::SubB} inv: self.value > 0");
    assertTrue(rs.requiresFullEvaluation());
    assertTrue(rs.extensionTypes().containsAll(Set.of(cls("SubA"), cls("SubB"))));
  }

  /** The registered metamodels are fixed while Reactions run (#35): no dependency. */
  @Test
  void ecoreClassExtensionAddsNoDependency() {
    ReadSet rs = readSet("context edge::Root inv: ecore::EPackage.allInstances().size() > 0");
    assertFalse(rs.requiresFullEvaluation());
    assertEquals(Set.of(cls("Root")), rs.extensionTypes());
  }

  /** closure() reads to any depth: the constraint is evaluated fully. */
  @Test
  void closureForcesFullEvaluation() {
    assertTrue(
        readSet("context edge::Item inv: self.closure(i | i.next).size() >= 0")
            .requiresFullEvaluation());
  }

  @Test
  void uncompilableConstraintHasNoReadSet() {
    CompiledConstraint compiled =
        CompiledConstraint.compile("context edge::Item inv: self.nope > 0", FX.model().wrapper());
    assertFalse(compiled.isCompiled());
    assertNull(compiled.analysis().readSet());
  }
}
