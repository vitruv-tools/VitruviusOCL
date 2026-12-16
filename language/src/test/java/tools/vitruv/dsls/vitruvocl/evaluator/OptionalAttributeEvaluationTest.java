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

package tools.vitruv.dsls.vitruvocl.evaluator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.vitruv.dsls.vitruvocl.compiler.VitruvOCLCompiler;
import tools.vitruv.dsls.vitruvocl.incremental.support.EdgeFixture;

/**
 * An attribute that EMF may return as {@code null} (lower bound 0, no primitive type, no default)
 * is {@code ¿T?}: an unset value is empty, and operations on it pass the emptiness on. The rows use
 * the unset {@code instanceClassName} of the dynamic class {@code edge::Root} and its set {@code
 * name}; each constraint is evaluated for both roots of the fixture.
 */
class OptionalAttributeEvaluationTest {

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiterString = "=>",
      quoteCharacter = '`',
      textBlock =
          """
          edge::Root.instanceClassName.isEmpty()                         => 0
          edge::Root.instanceClassName.notEmpty()                        => 2
          edge::Root.instanceClassName.toUpper().isEmpty()               => 0
          edge::Root.instanceClassName.length().isEmpty()                => 0
          edge::Root.instanceClassName.indexOf("x").isEmpty()            => 0
          edge::Root.instanceClassName.substring(1, 2).isEmpty()         => 0
          edge::Root.instanceClassName.equalsIgnoreCase("x").isEmpty()   => 0
          edge::Root.instanceClassName.substituteAll("a", "b").isEmpty() => 0
          edge::Root.instanceClassName.characters().isEmpty()            => 0
          "a".concat(edge::Root.instanceClassName).isEmpty()             => 0
          "abc".substituteAll(edge::Root.instanceClassName, "x").isEmpty() => 0
          edge::Root.instanceClassName.matches("x")                      => 0
          not edge::Root.instanceClassName.matches("x")                  => 0
          if edge::Root.instanceClassName.matches("x") then false else true endif => 0
          edge::Root.instanceClassName.matches("x") implies false        => 0
          edge::Root.name.matches("R.*")                                 => 0
          edge::Root.name.matches("X.*")                                 => 2
          edge::Root.name.length() == 4                                  => 0
          not edge::Root.name.matches("X.*")                             => 0
          edge::Root.name.concat("!") == "Root!"                         => 0
          """)
  void unsetAttributeIsEmpty(String body, int violations) {
    VitruvOCLCompiler compiler =
        new VitruvOCLCompiler(EdgeFixture.create().model().wrapper(), null);

    compiler.compile("context edge::Root inv: " + body);

    assertFalse(compiler.hasErrors(), () -> body + " " + compiler.getErrors().getErrors());
    assertEquals(violations, compiler.getLastEvaluator().getViolationRecords().size(), body);
  }
}
