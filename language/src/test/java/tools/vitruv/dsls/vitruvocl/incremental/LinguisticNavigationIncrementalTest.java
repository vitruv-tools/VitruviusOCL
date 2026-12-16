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

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.eclipse.emf.ecore.EObject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.vitruv.change.atomic.EChange;
import tools.vitruv.dsls.vitruvocl.incremental.support.EdgeFixture;

/**
 * Incremental evaluation of linguistic navigation (#35): a containment change re-evaluates exactly
 * the constraints whose containment operations can see it, a feature change those that read the
 * feature (also reflectively through {@code eGet}), and reads of the metamodel never trigger a
 * re-evaluation. Every transaction is verified against a full evaluation (oracle).
 */
class LinguisticNavigationIncrementalTest {

  /** eContainer() of an Item: only a move of an Item changes it. */
  private static final String CONTAINER =
      "context edge::Item inv: self.introspect().eContainer().notEmpty()";

  /** eContents() of a Root: a move into or out of a Root changes it. */
  private static final String CONTENTS =
      "context edge::Root inv: self.introspect().eContents().size() <= 10";

  /** eAllContents() through the shorthand: any containment change may change it. */
  private static final String ALL_CONTENTS =
      "context edge::Root inv: self.#eAllContents()#.size() <= 20";

  /** eGet(f) on an Other: any feature of an Other. */
  private static final String REFLECTIVE =
      "context edge::Other inv: self.introspect().eGet(edge::Other.eStructuralFeatures.first())"
          + ".size() <= 1";

  /** eClass() and Ecore navigation: the metamodel only. */
  private static final String META = "context edge::Item inv: self.#eClass().name#.size() > 0";

  /** The extension of an Ecore class: the metamodel only. */
  private static final String ECORE_EXTENSION =
      "context edge::Root inv: ecore::EClass.allInstances().size() > 0";

  private static final List<String> ALL =
      List.of(CONTAINER, CONTENTS, ALL_CONTENTS, REFLECTIVE, META, ECORE_EXTENSION);

  /** Moves the Other "x" from the first to the second root: a containment change, no Item. */
  private static void moveOther(EdgeFixture fx) {
    EdgeFixture.list(fx.root(2), "others").add(fx.find("x"));
  }

  /** Moves the Item "a1" from the first to the second root. */
  private static void moveItem(EdgeFixture fx) {
    EdgeFixture.list(fx.root(2), "items").add(fx.find("a1"));
  }

  /** Changes an attribute of an Item: no containment change. */
  private static void changeItemValue(EdgeFixture fx) {
    EObject a1 = fx.find("a1");
    a1.eSet(EdgeFixture.feature(a1, "value"), 9);
  }

  /** Changes an attribute of an Other. */
  private static void changeOtherLabel(EdgeFixture fx) {
    EObject x = fx.find("x");
    x.eSet(EdgeFixture.feature(x, "label"), "q");
  }

  static Stream<Arguments> cases() {
    Map<String, Consumer<EdgeFixture>> edits =
        Map.of(
            "moveOther", LinguisticNavigationIncrementalTest::moveOther,
            "moveItem", LinguisticNavigationIncrementalTest::moveItem,
            "changeItemValue", LinguisticNavigationIncrementalTest::changeItemValue,
            "changeOtherLabel", LinguisticNavigationIncrementalTest::changeOtherLabel);
    // edit -> constraints that must be re-evaluated; all others are skipped
    Map<String, List<String>> evaluated =
        Map.of(
            // the moved Other also changes the extension of Other (REFLECTIVE's context)
            "moveOther", List.of(CONTENTS, ALL_CONTENTS, REFLECTIVE),
            "moveItem", List.of(CONTAINER, CONTENTS, ALL_CONTENTS, META),
            "changeItemValue", List.of(),
            "changeOtherLabel", List.of(REFLECTIVE));
    Stream.Builder<Arguments> cases = Stream.builder();
    for (IncrementalLevel level :
        List.of(
            IncrementalLevel.READ_SET,
            IncrementalLevel.POLARITY,
            IncrementalLevel.RELEVANT_INSTANCES)) {
      for (String edit : List.of("moveOther", "moveItem", "changeItemValue", "changeOtherLabel")) {
        for (String constraint : ALL) {
          boolean expected = evaluated.get(edit).contains(constraint);
          cases.add(Arguments.of(level, edit, constraint, edits.get(edit), expected));
        }
      }
    }
    return cases.build();
  }

  @ParameterizedTest(name = "{0} {1}: {2} evaluated={4}")
  @MethodSource("cases")
  void reEvaluatesExactlyTheAffectedConstraint(
      IncrementalLevel level,
      String editName,
      String constraint,
      Consumer<EdgeFixture> edit,
      boolean expectEvaluated) {
    IncrementalStats stats = statsAfter(List.of(constraint), level, edit);

    assertEquals(expectEvaluated ? 1 : 0, stats.constraintsEvaluated(), stats.toString());
    assertEquals(expectEvaluated ? 0 : 1, stats.constraintsSkipped(), stats.toString());
  }

  /**
   * One session with all constraints: moving an Other re-evaluates CONTENTS and ALL_CONTENTS
   * (containment) and REFLECTIVE (extension of Other), but not CONTAINER (no Item moved).
   */
  @ParameterizedTest
  @EnumSource(
      value = IncrementalLevel.class,
      names = {"READ_SET", "POLARITY", "RELEVANT_INSTANCES"})
  void containmentChangeReEvaluatesExactlyTheAffectedConstraints(IncrementalLevel level) {
    IncrementalStats stats =
        statsAfter(ALL, level, LinguisticNavigationIncrementalTest::moveOther);

    assertEquals(3, stats.constraintsEvaluated(), stats.toString());
    assertEquals(ALL.size() - 3, stats.constraintsSkipped(), stats.toString());
  }

  private static IncrementalStats statsAfter(
      List<String> constraints, IncrementalLevel level, Consumer<EdgeFixture> edit) {
    EdgeFixture fx = EdgeFixture.create();
    try (IncrementalSession session =
        new IncrementalSession(
            constraints, fx.model().wrapper(), IncrementalConfig.of(level).withVerify(true))) {
      session.initialize();
      List<EChange<EObject>> tx = fx.model().record(() -> edit.accept(fx));
      return session.onTransaction(tx).stats();
    }
  }
}
