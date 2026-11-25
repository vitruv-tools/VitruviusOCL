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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
   * The meta-level reads of linguistic navigation are not tracked: a shorthand {@code #…#} (#33)
   * forces full evaluation like its long form, also if its steps hold iterators, and compiling it
   * does not fail in the path and polarity analyses.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "context edge::Item inv: self.#eContainer()#.isEmpty() or true",
        "context edge::Root inv: self.items.#eClass()#.name.includes(\"SubA\")",
        "context edge::Root inv: self.#eContents().select(m | m.eClass().name == \"SubA\")#"
            + ".size() >= 0",
        "context edge::Root inv: self.introspect().eContents().element().size() >= 0"
      })
  void linguisticNavigationForcesFullEvaluation(String constraint) {
    assertTrue(readSet(constraint).requiresFullEvaluation(), constraint);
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

  /** The registered metamodels change without model events (#34): evaluate fully. */
  @Test
  void ecoreClassExtensionForcesFullEvaluation() {
    assertTrue(
        readSet("context edge::Root inv: ecore::EPackage.allInstances().size() > 0")
            .requiresFullEvaluation());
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
