/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.devtools.jvmtools.convert.psi2k

import com.google.devtools.jvmtools.analysis.CfgRoot
import com.google.devtools.jvmtools.analysis.State
import com.google.devtools.jvmtools.analysis.UAnalysis
import com.google.devtools.jvmtools.analysis.nullness.Nullness
import com.google.devtools.jvmtools.analysis.nullness.NullnessAnalysis.nullness
import com.google.devtools.jvmtools.analysis.nullness.hasNullableAnno
import com.google.devtools.jvmtools.analysis.nullness.hasNullableBound
import com.google.devtools.jvmtools.analysis.nullness.indicatesNonNull
import com.google.devtools.jvmtools.analysis.nullness.indicatesNullable
import com.google.devtools.jvmtools.analysis.nullness.isInNullMarkedScope
import com.google.devtools.jvmtools.analysis.nullness.isJavaDeclaration
import com.google.devtools.jvmtools.analysis.nullness.returnValueNullness
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiType
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.TypeConversionUtil
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UFile
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.toUElementOfType

// Helpers for deciding whether Psi2kTranslator should keep a supertype's nullable return contract
// on an unannotated overriding method.

/** [NullnessAnalysis] results for a file along with the non-private methods it refined. */
internal data class FileNullness(
  /** Analysis results for each method or lambda in the file. */
  val nullness: (CfgRoot) -> UAnalysis<State<Nullness>>,
  /**
   * Non-private overrides of `@Nullable` supertype methods whose return nullness was inferred from
   * their bodies, so they may be translated with nullable return types.
   */
  val refinedOverrides: Set<PsiMethod>,
)

/**
 * Runs [NullnessAnalysis] on the receiver file, inferring the return nullness of unannotated
 * non-private overrides of `@Nullable` supertype methods as part of the interprocedural analysis,
 * so that same-file callers see their (possibly nullable) return values consistently.
 */
internal fun UFile.analyzeNullnessWithRefinedOverrides(): FileNullness {
  val candidates =
    PsiTreeUtil.findChildrenOfType(sourcePsi, PsiMethod::class.java)
      .filter { !it.hasModifierProperty(PsiModifier.PRIVATE) && it.overridesNullableReturn() }
      .toSet()
  val refinedOverrides =
    candidates.filterTo(mutableSetOf()) { !it.overridesSameFileNonNullMethod(candidates) }
  val results = nullness(refinedOverrides)
  return FileNullness({ results[it] }, refinedOverrides)
}

/**
 * Returns whether [NullnessAnalysis] infers that the receiver method can return `null` (or a
 * parametric type without a nullable bound).
 */
internal fun PsiMethod.hasInferredNullableReturnValue(
  nullness: (CfgRoot) -> UAnalysis<State<Nullness>>
): Boolean {
  val uMethod = toUElementOfType<UMethod>() ?: return false
  val methodNullness = nullness(CfgRoot.of(uMethod))
  val value =
    uMethod.returnValueNullness(methodNullness[uMethod as UElement]) {
      nullness(CfgRoot.of(it))[it]
    } ?: Nullness.BOTTOM
  return Nullness.NULL.implies(value) ||
    (value == Nullness.PARAMETRIC && returnType?.hasNullableBound() != true)
}

/**
 * Returns whether the receiver overrides a method in the same file that has a non-null return
 * contract and isn't among [candidates] that may themselves be translated as returning nullable.
 */
private fun PsiMethod.overridesSameFileNonNullMethod(candidates: Set<PsiMethod>): Boolean {
  val queue = ArrayDeque<PsiMethod>()
  val seenSupers = mutableSetOf<PsiMethod>()
  queue.addAll(findSuperMethods())
  while (queue.isNotEmpty()) {
    val superMethod = queue.removeFirst()
    if (!seenSupers.add(superMethod)) continue
    if (
      superMethod.containingFile == containingFile &&
        !superMethod.isExplicitlyNullableReturn() &&
        !indicatesNullable(superMethod.substitutedReturnType(containingClass)) &&
        superMethod !in candidates
    ) {
      return true
    }
    queue.addAll(superMethod.findSuperMethods())
  }
  return false
}

/** Returns whether the receiver or its return type is explicitly annotated as nullable. */
private fun PsiMethod.isExplicitlyNullableReturn(): Boolean =
  hasNullableAnno(this) || indicatesNullable(returnTypeElement) || indicatesNullable(returnType)

/** Returns whether the receiver's return type is explicitly annotated as non-null. */
private fun PsiMethod.isExplicitlyNonNullReturn(): Boolean =
  indicatesNonNull(modifierList, useTypeAnnos = returnType !is PsiArrayType) ||
    indicatesNonNull(returnTypeElement) ||
    indicatesNonNull(returnType)

/**
 * Returns whether the receiver lacks explicit `@NonNull` and `@Nullable` return annotations,
 * overrides at least one supertype method whose return contract is `@Nullable` (directly or via
 * generic substitution), and does not override any supertype method that requires a non-null Kotlin
 * return contract.
 *
 * Explicitly `@Nullable` methods are already translated as returning nullable, so they don't need
 * refinement (and refining them could wrongly block their overrides from returning nullable, since
 * declaration annotations aren't reflected in [substitutedReturnType]).
 */
internal fun PsiMethod.overridesNullableReturn(): Boolean {
  if (
    isConstructor ||
      hasModifierProperty(PsiModifier.STATIC) ||
      returnType is PsiPrimitiveType ||
      isExplicitlyNonNullReturn() ||
      isExplicitlyNullableReturn()
  ) {
    return false
  }
  val subClass = containingClass
  val visited = mutableSetOf<PsiMethod>()
  val queue = ArrayDeque<PsiMethod>()
  queue.addAll(findSuperMethods())
  var foundNullableSuper = false
  while (queue.isNotEmpty()) {
    val superMethod = queue.removeFirst()
    if (!visited.add(superMethod)) continue
    val substitutedReturn = superMethod.substitutedReturnType(subClass)
    val superIsNullable =
      superMethod.isExplicitlyNullableReturn() || indicatesNullable(substitutedReturn)
    // A non-nullable Kotlin or @NullMarked Java supermethod requires a non-null override (even for
    // an unannotated type parameter with a nullable bound, since `U?` is not a subtype of `U`).
    // Same-file @NullMarked methods with bodies are exempted here because they may themselves be
    // widened and are checked by `overridesSameFileNonNullMethod`.
    val superRequiresNonNull =
      superMethod.isExplicitlyNonNullReturn() ||
        indicatesNonNull(substitutedReturn) ||
        (!superIsNullable &&
          (!superMethod.isJavaDeclaration() ||
            (superMethod.isInNullMarkedScope() &&
              (superMethod.body == null || superMethod.containingFile != containingFile))))
    if (superRequiresNonNull) {
      return false
    }
    if (superIsNullable) {
      foundNullableSuper = true
    }
    queue.addAll(superMethod.findSuperMethods())
  }
  return foundNullableSuper
}

/**
 * Returns the receiver's return type with the type arguments that [subClass] supplies for the
 * receiver's declaring class substituted, or `null` if that can't be determined.
 */
internal fun PsiMethod.substitutedReturnType(subClass: PsiClass?): PsiType? {
  val superClass = containingClass ?: return null
  if (subClass == null || !InheritanceUtil.isInheritorOrSelf(subClass, superClass, true)) {
    return null
  }
  return TypeConversionUtil.getSuperClassSubstitutor(superClass, subClass, PsiSubstitutor.EMPTY)
    .substitute(returnType)
}
