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

package tools.vitruv.dsls.vitruvocl.typechecker;

import java.util.List;
import org.antlr.v4.runtime.ParserRuleContext;
import tools.vitruv.dsls.vitruvocl.VitruvOCLParser;

/**
 * Type names in value position (#34, reification): a qualified class name {@code pkg::C} is the
 * type {@code C} only as the receiver of a classifier operation ({@code allInstances()}, {@code
 * allDirectInstances()}, {@code allIndirectInstances()}); anywhere else it is a value, the {@code
 * ecore::EClass} of {@code C} — e.g. {@code pkg::C.name}, {@code x.eClass() == pkg::C} or {@code
 * pkg::C.oclSubtypes()}. Shared by the type checker, the evaluator and the analyses.
 */
public final class TypeNames {

  private TypeNames() {}

  /**
   * Whether the qualified class name {@code ctx} ({@code pkg::C} and its navigation) denotes the
   * {@code EClass} of {@code C} as a value. It does not as the receiver of a classifier operation,
   * and not as the type of a correspondence filter {@code select(~, Type = pkg::C)}.
   *
   * @param ctx the qualified name
   * @return true if {@code pkg::C} is a value
   */
  public static boolean isClassValue(VitruvOCLParser.PrefixedQualifiedContext ctx) {
    List<VitruvOCLParser.NavigationChainCSContext> navigation = ctx.navigationChainCS();
    if (!navigation.isEmpty()) {
      return !isClassifierOperation(navigation.get(0));
    }
    return !isCorrespondenceTypeFilter(ctx);
  }

  /** Whether {@code ctx} is the whole type expression of a filter {@code Type = pkg::C}. */
  private static boolean isCorrespondenceTypeFilter(VitruvOCLParser.PrefixedQualifiedContext ctx) {
    ParserRuleContext current = ctx;
    while (current != null) {
      if (current instanceof VitruvOCLParser.CorrTypeFilterContext filter) {
        return filter.type.getStart() == ctx.getStart() && filter.type.getStop() == ctx.getStop();
      }
      // a misspelled option ('Typ = pkg::C') most likely meant the type filter
      if (current instanceof VitruvOCLParser.UnknownFilterOptionContext filter) {
        return filter.badVal.getStart() == ctx.getStart()
            && filter.badVal.getStop() == ctx.getStop();
      }
      current = current.getParent();
    }
    return false;
  }

  private static boolean isClassifierOperation(VitruvOCLParser.NavigationChainCSContext step) {
    if (!(step.navigationTargetCS() instanceof VitruvOCLParser.OperationNavContext op)) {
      return false;
    }
    VitruvOCLParser.OperationCallContext call = op.operationCall();
    if (call instanceof VitruvOCLParser.CollectionOperationContext collection) {
      VitruvOCLParser.CollectionOpCSContext operation = collection.collectionOpCS();
      return operation instanceof VitruvOCLParser.AllInstancesOpContext
          || operation instanceof VitruvOCLParser.AllDirectInstancesOpContext
          || operation instanceof VitruvOCLParser.AllIndirectInstancesOpContext;
    }
    // misspelled calls of the classifier operations keep their dedicated errors
    if (call instanceof VitruvOCLParser.NoArgOpWithArgsContext wrong) {
      return wrong.op.getText().startsWith("all");
    }
    if (call instanceof VitruvOCLParser.OpMissingParensContext wrong) {
      return wrong.op.getText().startsWith("all");
    }
    return false;
  }
}
