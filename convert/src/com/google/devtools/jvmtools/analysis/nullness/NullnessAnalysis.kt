/*
 * Copyright 2024 Google LLC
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

package com.google.devtools.jvmtools.analysis.nullness

import com.google.devtools.jvmtools.convert.util.runIf
import com.google.devtools.jvmtools.analysis.CfgForeachIteratedExpression
import com.google.devtools.jvmtools.analysis.CfgRoot
import com.google.devtools.jvmtools.analysis.CfgSwitchBranchExpression
import com.google.devtools.jvmtools.analysis.InterproceduralAnalysisBuilder
import com.google.devtools.jvmtools.analysis.InterproceduralResult
import com.google.devtools.jvmtools.analysis.State
import com.google.devtools.jvmtools.analysis.TransferInput
import com.google.devtools.jvmtools.analysis.TransferResult
import com.google.devtools.jvmtools.analysis.Tuple
import com.google.devtools.jvmtools.analysis.UDataflowResult
import com.google.devtools.jvmtools.analysis.UInterproceduralAnalysisContext
import com.google.devtools.jvmtools.analysis.UTransferFunction
import com.intellij.lang.java.JavaLanguage
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiField
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiTypes
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiUtil.extractIterableTypeParameter
import com.intellij.psi.util.TypeConversionUtil
import org.jetbrains.uast.UArrayAccessExpression
import org.jetbrains.uast.UBinaryExpression
import org.jetbrains.uast.UBinaryExpressionWithType
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UCallableReferenceExpression
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UClassLiteralExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.UFile
import org.jetbrains.uast.UForEachExpression
import org.jetbrains.uast.UIfExpression
import org.jetbrains.uast.ULambdaExpression
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.ULocalVariable
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UObjectLiteralExpression
import org.jetbrains.uast.UParameter
import org.jetbrains.uast.UParenthesizedExpression
import org.jetbrains.uast.UPolyadicExpression
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.UReferenceExpression
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.USuperExpression
import org.jetbrains.uast.UThisExpression
import org.jetbrains.uast.UUnaryExpression
import org.jetbrains.uast.UastBinaryExpressionWithTypeKind
import org.jetbrains.uast.UastBinaryOperator
import org.jetbrains.uast.UastCallKind
import org.jetbrains.uast.UastPrefixOperator
import org.jetbrains.uast.getParentOfType
import org.jetbrains.uast.internal.acceptList
import org.jetbrains.uast.resolveToUElementOfType
import org.jetbrains.uast.toUElementOfType
import org.jetbrains.uast.visitor.AbstractUastVisitor
import org.jetbrains.uast.visitor.UastTypedVisitor

/** [Nullness] dataflow analysis that aims to imitate Kotlin's nullness type system. */
object NullnessAnalysis {
  internal val BOTTOM = State.empty<Nullness>()

  /**
   * Runs [NullnessAnalysis] interprocedurally over all methods and lambdas in the receiver file.
   *
   * @param refinableMethods non-private methods in the receiver file whose return values should be
   *   inferred from their bodies at call sites (like private methods) instead of trusting their
   *   annotations — typically unannotated overrides of `@Nullable` supertype methods. They're
   *   analyzed using their declared parameter nullness rather than the arguments at each call site,
   *   since they can also be called from elsewhere.
   */
  fun UFile.nullness(
    refinableMethods: Set<PsiMethod> = emptySet()
  ): InterproceduralResult<CfgRoot, State<Nullness>> {
    val result =
      InterproceduralAnalysisBuilder<CfgRoot, State<Nullness>>(BOTTOM) { ctx ->
        fun analyzeLambda(lambda: ULambdaExpression): State<Nullness> =
          ctx.dataflowResult(CfgRoot.of(lambda)).finalResult

        fun refinedReturnNullness(
          method: UMethod,
          visited: Set<PsiMethod> = emptySet(),
        ): Nullness? {
          val dataflowResult = ctx.dataflowResult(CfgRoot.of(method)).finalResult
          val inferred =
            method
              .returnValueNullness(dataflowResult, ::analyzeLambda)
              ?.let { it join nullnessFromAnnotation(method.returnType, method) }
              ?.let {
                when {
                  it != Nullness.PARAMETRIC -> it
                  // Parametric values returned through a type without a nullable bound (e.g.,
                  // `Object`) can be null, matching PsiMethod.hasInferredNullableReturnValue.
                  method.returnType?.hasNullableBound() != true -> Nullness.NULLABLE
                  else -> null
                }
              }
          if (inferred != null && Nullness.NULL.implies(inferred)) {
            val nextVisited = visited + method.javaPsi
            val subClass = method.javaPsi.containingClass
            // A refined override can only return nullable if every refined supermethod it
            // overrides also returns nullable (either via inference or generic substitution,
            // matching Psi2kTranslator.inferredNullableReturn).
            val blockedBySuper =
              method.javaPsi.findSuperMethods().any { superPsi ->
                if (
                  superPsi !in refinableMethods ||
                    superPsi in nextVisited ||
                    indicatesNullable(superPsi.substitutedReturnType(subClass))
                ) {
                  return@any false
                }
                val superU = superPsi.toUElementOfType<UMethod>() ?: return@any false
                val superNullness = refinedReturnNullness(superU, nextVisited)
                superNullness == null || !Nullness.NULL.implies(superNullness)
              }
            if (blockedBySuper) return null
          }
          return inferred
        }

        NullnessTransfer(
          root = ctx.analysisKey.callee.rootNode,
          analyzeLambda = ::analyzeLambda,
          analyzeCallee = callee@{ call, state ->
              val callee = call.resolveToUElementOfType<UMethod>() ?: return@callee null
              if (callee.javaPsi in refinableMethods) {
                // TODO(b/598651597): also consider overrides of refinable methods, and analyze
                // callers in other files consistently with the inferred return nullness
                return@callee refinedReturnNullness(callee)
              }
              // Trust annotations for non-private methods for now, since we can't fully analyze
              // their call graphs.
              if (!callee.hasModifierProperty(PsiModifier.PRIVATE)) return@callee null

              // Methods with type parameters are complicated because they might be parametric,
              // so skip those for now as well.
              // TODO(b/384955376): include methods with type parameters in interprocedural analysis
              if (callee.hasTypeParameters()) return@callee null

              val storeContents = mutableMapOf<PsiVariable, Nullness>()
              callee.parameterList.parameters.forEachIndexed { index, param ->
                if ((param.type as? PsiClassType)?.resolve() is PsiTypeParameter) return@callee null
                // Always honor callee annotations but join with what we know about arguments
                storeContents[param] =
                  nullnessFromAnnotation(param.type, param) join
                    (state.value[call.getArgumentForParameter(index)] ?: Nullness.BOTTOM)
              }

              val root = CfgRoot.of(callee)
              val dataflowResult =
                ctx.dataflowResult(root, ctx.capturedState(root, storeContents)).finalResult

              callee
                .returnValueNullness(dataflowResult, ::analyzeLambda)
                .takeIf { it != Nullness.PARAMETRIC }
                ?.let {
                  // If we get a result, join it with callee annotation
                  it join nullnessFromAnnotation(callee.returnType, callee)
                }
            },
        )
      }
    accept(
      object : AbstractUastVisitor() {
        override fun visitMethod(node: UMethod): Boolean {
          if (node.sourcePsi != null) {
            val root = CfgRoot.of(node)
            result.addRoot(root) { ctx -> ctx.initialState(root) }
          }
          return super.visitMethod(node)
        }

        override fun visitLambdaExpression(node: ULambdaExpression): Boolean {
          // We'll usually visit lambdas in the course of analyzing the surrounding method, but to
          // guarantee data for all lambdas we also treat them as roots.
          val root = CfgRoot.of(node)
          result.addRoot(root) { ctx -> ctx.initialState(root) }
          return super.visitLambdaExpression(node)
        }
      }
    )
    return result.build()
  }

  private fun UInterproceduralAnalysisContext<CfgRoot, State<Nullness>>.dataflowResult(
    root: CfgRoot
  ): UDataflowResult<State<Nullness>> = dataflowResult(root, initialState(root))

  /**
   * Returns the initial [State.store] to use for the given analysis [root], which includes:
   * 1. the given root's parameters based on their annotations, and
   * 2. any captured final variables with the inferred analysis result at the point in the outer
   *    scope where the variable is captured.
   */
  private fun UInterproceduralAnalysisContext<CfgRoot, State<Nullness>>.initialState(
    root: CfgRoot
  ): State<Nullness> {
    val storeContents = mutableMapOf<PsiVariable, Nullness>()

    @Suppress("DEPRECATION") // .psi gives us a PsiParameter
    when (root) {
      is CfgRoot.Method -> root.rootNode.uastParameters
      is CfgRoot.Lambda -> root.rootNode.valueParameters
    }.associateTo(storeContents) { it.psi to nullnessFromAnnotation(it.type, it) }

    if (root is CfgRoot.Lambda) {
      // Try to refine lambda parameters based on surrounding call arguments
      val enclosing =
        when (
          val rootNode =
            root.rootNode.getParentOfType(
              strict = true,
              UMethod::class.java,
              ULambdaExpression::class.java,
            )
        ) {
          is UMethod -> CfgRoot.of(rootNode)
          is ULambdaExpression -> CfgRoot.of(rootNode)
          else -> null
        }
      if (enclosing != null) {
        root.rootNode.refineFromArguments(
          storeContents,
          analysis = { dataflowResult(enclosing)[it] },
          analyzeLambda = { dataflowResult(CfgRoot.of(it)).finalResult },
        )
      }
    }

    return capturedState(root, storeContents)
  }

  private fun UInterproceduralAnalysisContext<CfgRoot, State<Nullness>>.capturedState(
    root: CfgRoot,
    storeContents: MutableMap<PsiVariable, Nullness>,
  ): State<Nullness> {
    val seen = referencedVariables(root)
    seen.removeAll(storeContents.keys)
    if (root.rootNode.lang != JavaLanguage.INSTANCE) {
      // In Java, captured variables are effectively final; otherwise, exclude non-final variables
      seen.removeIf { !it.hasModifierProperty(PsiModifier.FINAL) }
    }
    if (seen.isEmpty()) return State.withStore(storeContents) // no captured variables

    // Node to query analysis results at, which is the enclosing object literal or lambda
    var query: UExpression? =
      when (root) {
        is CfgRoot.Method -> root.rootNode.getParentOfType<UObjectLiteralExpression>()
        is CfgRoot.Lambda -> root.rootNode
      }
    // Analysis root for `query`, which we'll search for by walking query's parents
    var queryRoot: UElement? = query
    while (seen.isNotEmpty() && query != null && queryRoot != null) {
      queryRoot = queryRoot.uastParent
      if (queryRoot is UMethod) {
        val cfgRoot = CfgRoot.of(queryRoot)
        dataflowResult(cfgRoot)[query].store.addAvailableKeys(storeContents, seen)
        // Continue with enclosing object literal if any
        query = queryRoot.getParentOfType<UObjectLiteralExpression>()
        queryRoot = query
      } else if (queryRoot is ULambdaExpression) {
        val cfgRoot = CfgRoot.of(queryRoot)
        dataflowResult(cfgRoot)[query].store.addAvailableKeys(storeContents, seen)
        query = queryRoot
      }
    }
    return State.withStore(storeContents)
  }

  private fun referencedVariables(root: CfgRoot): MutableSet<PsiVariable> {
    val seen = mutableSetOf<PsiVariable>()
    root.rootNode.accept(
      object : AbstractUastVisitor() {
        override fun visitMethod(node: UMethod): Boolean =
          node != root.rootNode // don't visit nested methods

        override fun visitClass(node: UClass): Boolean = true // don't visit nested classes

        override fun visitLambdaExpression(node: ULambdaExpression): Boolean =
          node != root.rootNode // don't visit nested lambdas

        override fun visitObjectLiteralExpression(node: UObjectLiteralExpression): Boolean {
          node.receiver?.accept(this)
          node.valueArguments.acceptList(this)
          return true // don't visit object literal body
        }

        override fun visitSimpleNameReferenceExpression(
          node: USimpleNameReferenceExpression
        ): Boolean {
          val referee = node.resolve()
          if (referee is PsiLocalVariable || referee is PsiParameter) {
            seen += referee as PsiVariable
          }
          return super.visitSimpleNameReferenceExpression(node)
        }
      }
    )
    return seen
  }

  private fun PsiMethod.substitutedReturnType(subClass: PsiClass?): PsiType? {
    val superClass = containingClass ?: return null
    if (subClass == null || !InheritanceUtil.isInheritorOrSelf(subClass, superClass, true)) {
      return null
    }
    return TypeConversionUtil.getSuperClassSubstitutor(superClass, subClass, PsiSubstitutor.EMPTY)
      .substitute(returnType)
  }

  private fun Tuple<PsiVariable, Nullness>.addAvailableKeys(
    dest: MutableMap<PsiVariable, Nullness>,
    wanted: MutableSet<PsiVariable>,
  ) {
    val iter = wanted.iterator()
    while (iter.hasNext()) {
      val storeKey = iter.next()
      this[storeKey]?.let {
        dest.putIfAbsent(storeKey, it)
        iter.remove()
      }
    }
  }
}

/** Transfer function for tracking reference [Nullness] similar to how Kotlin would. */
private class NullnessTransfer(
  /** The root node of what's being analyzed, i.e., a [CfgRoot.rootNode]. */
  private val root: UElement,
  /** Produces interprocedural analysis result of the given lambda as needed by [resultNullness]. */
  private val analyzeLambda: (ULambdaExpression) -> State<Nullness>,
  /**
   * Analysis function that given a call site and current analysis state returns the callee's return
   * value [Nullness] or `null` if interprocedural analysis is not supported for this call.
   */
  private val analyzeCallee: (UCallExpression, State<Nullness>) -> Nullness?,
) : UTransferFunction<State<Nullness>> {
  override val bottom: State<Nullness>
    get() = NullnessAnalysis.BOTTOM

  private val javaLangIterable: PsiClass by lazy {
    PsiType.getTypeByName(
        "java.lang.Iterable",
        root.sourcePsi?.project!!,
        root.sourcePsi?.resolveScope!!,
      )
      .resolve()!!
  }
  private val throwableType: PsiClassType by lazy {
    PsiType.getJavaLangThrowable(root.sourcePsi?.manager!!, root.sourcePsi?.resolveScope!!)
  }

  override fun visitLocalVariable(
    node: ULocalVariable,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> {
    val state = data.value()
    val value = node.uastInitializer?.let { state.value[it] } ?: Nullness.BOTTOM
    @Suppress("DEPRECATION") // .psi gives us a PsiLocalVariable
    return TransferResult.normal(State(state.value, state.store.withMapping(node.psi, value)))
  }

  @Suppress("DEPRECATION") // .psi gives us a PsiParameter
  override fun visitParameter(
    node: UParameter,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> {
    val state = data.value()
    val value =
      when (val parent = node.uastParent) {
        is UMethod,
        is ULambdaExpression -> {
          check(state.store.containsKey(node.psi)) {
            "Method & lambda parameters should be in initial state, but $node missing: $data"
          }
          return super.visitParameter(node, data)
        }
        is UForEachExpression -> {
          parent.iteratedValue.resultNullness(
            state,
            analyzeLambda,
            javaLangIterable.typeParameters[0],
          )
            ?: run {
              val iteratedType =
                when (val iterableType = parent.iteratedValue.getExpressionType()) {
                  is PsiArrayType -> iterableType.componentType
                  is PsiClassType ->
                    extractIterableTypeParameter(iterableType, /* eraseTypeParameter= */ false)
                  else -> null // Shouldn't get here but let's assume non-null otherwise
                }
              nullnessFromAnnotation(iteratedType)
            }
        }
        else -> Nullness.NONULL // most parameters are non-null, e.g., caught exceptions
      }
    return TransferResult.normal(State(state.value, state.store.withMapping(node.psi, value)))
  }

  override fun visitArrayAccessExpression(
    node: UArrayAccessExpression,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> {
    val state = data.value()
    val value =
      node.resultNullness(state, analyzeLambda) ?: nullnessFromAnnotation(node.getExpressionType())
    return state.toNormalResult(node, value, dereference = node.receiver)
  }

  override fun visitBinaryExpression(
    node: UBinaryExpression,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> {
    fun identityEqualityStore(): State<Nullness> {
      val state = data.value()
      val impliedNullness =
        state.valueOrBottom(node.leftOperand) equate state.valueOrBottom(node.rightOperand)
      return if (impliedNullness == Nullness.BOTTOM) {
        bottom // Contradiction, so return bottom
      } else {
        val store =
          data.value().store +
            listOfNotNull(
              node.leftOperand.resolveTrackedVariable()?.let { it to impliedNullness },
              node.rightOperand.resolveTrackedVariable()?.let { it to impliedNullness },
            )
        State(state.value.withMapping(node, Nullness.NONULL), store)
      }
    }

    fun identityInequalityStore(): State<Nullness> {
      val state = data.value()
      var leftNullness = state.valueOrBottom(node.leftOperand)
      var rightNullness = state.valueOrBottom(node.rightOperand)
      if (leftNullness == Nullness.NULL) rightNullness = rightNullness equate Nullness.NONULL
      if (rightNullness == Nullness.NULL) leftNullness = leftNullness equate Nullness.NONULL

      return if (leftNullness == Nullness.BOTTOM || rightNullness == Nullness.BOTTOM) {
        bottom // Contradiction, so return bottom
      } else {
        val store =
          data.value().store +
            listOfNotNull(
              node.leftOperand.resolveTrackedVariable()?.let { it to leftNullness },
              node.rightOperand.resolveTrackedVariable()?.let { it to rightNullness },
            )
        State(state.value.withMapping(node, Nullness.NONULL), store)
      }
    }

    return when (node.operator) {
      UastBinaryOperator.IDENTITY_EQUALS ->
        TransferResult.conditional(identityEqualityStore(), identityInequalityStore())
      UastBinaryOperator.IDENTITY_NOT_EQUALS ->
        TransferResult.conditional(identityInequalityStore(), identityEqualityStore())
      else -> visitPolyadicExpression(node, data)
    }
  }

  override fun visitParenthesizedExpression(
    node: UParenthesizedExpression,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> =
    if (data.isConditional) {
      val trueState = data.value(condition = true)
      val falseState = data.value(condition = false)
      TransferResult.conditional(
        trueValue =
          State(
            trueState.value.withMapping(node, trueState.valueOrBottom(node.expression)),
            trueState.store,
          ),
        falseValue =
          State(
            falseState.value.withMapping(node, falseState.valueOrBottom(node.expression)),
            falseState.store,
          ),
        exceptionalValues = mapOf(throwableType to data.value()),
      )
    } else {
      val state = data.value()
      state.toNormalResult(node, state.valueOrBottom(node.expression))
    }

  override fun visitBinaryExpressionWithType(
    node: UBinaryExpressionWithType,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> {
    return when {
      node.operationKind == UastBinaryExpressionWithTypeKind.InstanceCheck.INSTANCE ->
        // `instanceof` can only be `true` for non-null values
        TransferResult.conditional(
          trueValue =
            State(
              data.value(condition = true).value.withMapping(node, Nullness.NONULL),
              data.value(condition = true).store +
                listOfNotNull(node.operand.resolveTrackedVariable()?.let { it to Nullness.NONULL }),
            ),
          falseValue =
            State(
              data.value(condition = false).value.withMapping(node, Nullness.NONULL),
              data.value(condition = false).store,
            ),
          exceptionalValues = mapOf(throwableType to data.value()),
        )
      node.operationKind is UastBinaryExpressionWithTypeKind.TypeCast -> {
        val state = data.value()
        val value =
          if (node.type is PsiPrimitiveType) {
            // Cast to primitive type unboxes, so result is non-null
            Nullness.NONULL
          } else {
            val operandNullness = state.valueOrBottom(node.operand)
            val castTypeNullness = nullnessFromAnnotation(node.type)
            when {
              castTypeNullness == Nullness.NULLABLE -> Nullness.NULLABLE
              indicatesNonNull(node.type) -> Nullness.NONULL
              operandNullness != Nullness.BOTTOM -> operandNullness
              else -> castTypeNullness
            }
          }
        state.toNormalResult(
          node,
          value,
          dereference = runIf(node.type is PsiPrimitiveType) { node.operand },
        )
      }
      else -> super.visitBinaryExpressionWithType(node, data)
    }
  }

  override fun visitPolyadicExpression(
    node: UPolyadicExpression,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> {
    return when {
      node.operator == UastBinaryOperator.ASSIGN -> {
        val state = data.value()
        val lastOperand =
          node.operands.lastOrNull() ?: return state.toNormalResult(node, Nullness.BOTTOM)
        val value = state.valueOrBottom(lastOperand)
        state.toNormalResult(node, value) {
          this +
            node.operands.dropLast(1).mapNotNull { operand ->
              operand.resolveTrackedVariable()?.let { it to value }
            }
        }
      }
      data.isConditional && node.getExpressionType() == PsiTypes.booleanType() -> {
        // Other operators return nonnull values, but preserve conditional results for Booleans
        TransferResult.conditional(
          trueValue =
            State(
              data.value(condition = true).value.withMapping(node, Nullness.NONULL),
              data.value(condition = true).store,
            ),
          falseValue =
            State(
              data.value(condition = false).value.withMapping(node, Nullness.NONULL),
              data.value(condition = false).store,
            ),
          exceptionalValues = mapOf(throwableType to data.value()),
        )
      }
      else -> {
        // Other operators return nonnull values
        // TODO(b/308816245): consider lhs of compound assignments non-null
        data.value().toNormalResult(node, Nullness.NONULL)
      }
    }
  }

  override fun visitUnaryExpression(node: UUnaryExpression, data: TransferInput<State<Nullness>>) =
    if (node.operator == UastPrefixOperator.LOGICAL_NOT && data.isConditional) {
      // Flip conditional stores; result is always non-null boolean
      TransferResult.conditional(
        trueValue =
          State(
            data.value(condition = false).value.withMapping(node, Nullness.NONULL),
            data.value(condition = false).store,
          ),
        falseValue =
          State(
            data.value(condition = true).value.withMapping(node, Nullness.NONULL),
            data.value(condition = true).store,
          ),
        exceptionalValues = mapOf(throwableType to data.value()),
      )
    } else {
      data.value().toNormalResult(node, Nullness.NONULL)
    }

  override fun visitIfExpression(
    node: UIfExpression,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> {
    val state = data.value()
    val value =
      if (node.isTernary) {
        state
          .valueOrBottom(node.thenExpression ?: node.condition)
          .join(state.valueOrBottom(node.elseExpression ?: node.condition))
      } else {
        Nullness.BOTTOM
      }
    return data.value().toNormalResult(node, value)
  }

  override fun visitLiteralExpression(
    node: ULiteralExpression,
    data: TransferInput<State<Nullness>>,
  ) = data.value().toNormalResult(node, if (node.isNull) Nullness.NULL else Nullness.NONULL)

  override fun visitClassLiteralExpression(
    node: UClassLiteralExpression,
    data: TransferInput<State<Nullness>>,
  ) = data.value().toNormalResult(node, Nullness.NONULL)

  override fun visitLambdaExpression(
    node: ULambdaExpression,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> = data.value().toNormalResult(node, Nullness.NONULL)

  override fun visitCallableReferenceExpression(
    node: UCallableReferenceExpression,
    data: TransferInput<State<Nullness>>,
  ) =
    // Callable references are non-null (like lambdas) but implicitly dereference any qualifier
    data.value().toNormalResult(node, Nullness.NONULL, dereference = node.qualifierExpression)

  override fun visitThisExpression(node: UThisExpression, data: TransferInput<State<Nullness>>) =
    // `this` references are non-null
    data.value().toNormalResult(node, Nullness.NONULL)

  override fun visitSuperExpression(node: USuperExpression, data: TransferInput<State<Nullness>>) =
    // `super` like `this` references are non-null
    data.value().toNormalResult(node, Nullness.NONULL)

  override fun visitCallExpression(
    node: UCallExpression,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> {
    if (
      node.kind == UastCallKind.CONSTRUCTOR_CALL ||
        node.kind == UastCallKind.NEW_ARRAY_WITH_DIMENSIONS ||
        node.kind == UastCallKind.NEW_ARRAY_WITH_INITIALIZER ||
        node.kind == UastCallKind.NESTED_ARRAY_INITIALIZER
    ) {
      // New objects are non-null (including arrays)
      return data.value().toNormalResult(node, Nullness.NONULL)
    }

    val state = data.value()
    val value =
      analyzeCallee(node, state)
        ?: node.resultNullness(state, analyzeLambda)
        ?: nullnessFromAnnotation(node.getExpressionType(), node.resolve())
    // TODO(b/308816245): havoc fields once we track them
    return state.toNormalResult(node, value, dereference = node.receiver)
  }

  override fun visitQualifiedReferenceExpression(
    node: UQualifiedReferenceExpression,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> =
    if (node.selector is UCallExpression) {
      // foo.bar() is modeled as a UQualifiedReferenceExpression containing a UCallExpression,
      // so pass through the UCallExpression's result instead of recalculating it
      val state = data.value()
      state.toNormalResult(node, state.valueOrBottom(node.selector))
    } else {
      visitReferenceExpression(node, data)
    }

  override fun visitReferenceExpression(
    node: UReferenceExpression,
    data: TransferInput<State<Nullness>>,
  ): TransferResult<State<Nullness>> {
    val state = data.value()
    val referee = node.resolve() as? PsiModifierListOwner
    // TODO(b/308816245): track fields
    val value = state.store[referee] ?: nullnessFromAnnotation(node.getExpressionType(), referee)
    return state.toNormalResult(
      node,
      value,
      dereference = (node as? UQualifiedReferenceExpression)?.receiver,
    )
  }

  override fun visitCfgForeachIteratedExpression(
    node: CfgForeachIteratedExpression,
    data: TransferInput<State<Nullness>>,
  ) = data.value().toNormalResult(node, Nullness.NONULL, dereference = node.wrappedExpression)

  override fun visitCfgSwitchBranchExpression(
    node: CfgSwitchBranchExpression,
    data: TransferInput<State<Nullness>>,
  ) = data.value().toNormalResult(node, Nullness.NONULL, dereference = node.wrappedExpression)

  /**
   * Returns a [TransferResult.normal] based on this one with the given [State.value] that
   * optionally reflects a dereference of the given node.
   *
   * If [dereference] resolves to a variable, that variable is marked as non-null in the result;
   * otherwise, the given store is included in the result as-is.
   */
  private fun State<Nullness>.toNormalResult(
    node: UExpression,
    newValue: Nullness,
    dereference: UExpression?,
  ) =
    toNormalResult(node, newValue) {
      val dereferenced = dereference?.resolveTrackedVariable()
      if (dereferenced != null) withMapping(dereferenced, Nullness.NONULL) else this
    }

  private inline fun State<Nullness>.toNormalResult(
    node: UExpression,
    newValue: Nullness,
    updateStore: Tuple<PsiVariable, Nullness>.() -> Tuple<PsiVariable, Nullness> = { store },
  ) =
    TransferResult.normal(
      State(value.withMapping(node, newValue), store.updateStore()),
      exceptionalValues = mapOf(throwableType to this),
    )

  private companion object {
    fun State<Nullness>.valueOrBottom(expression: UExpression): Nullness =
      value[expression] ?: Nullness.BOTTOM

    fun UExpression.resolveTrackedVariable(): PsiVariable? = accept(ResolveTrackedVariable, Unit)
  }

  private object ResolveTrackedVariable : UastTypedVisitor<Unit, PsiVariable?> {
    override fun visitElement(node: UElement, data: Unit): PsiVariable? = null

    override fun visitReferenceExpression(node: UReferenceExpression, data: Unit): PsiVariable? {
      val result = node.resolve() as? PsiVariable
      return if (result is PsiField) null else result // ignore fields
    }

    override fun visitParenthesizedExpression(
      node: UParenthesizedExpression,
      data: Unit,
    ): PsiVariable? = node.expression.accept(this, data)

    override fun visitBinaryExpression(node: UBinaryExpression, data: Unit): PsiVariable? =
      runIf(node.operator is UastBinaryOperator.AssignOperator) {
        // TODO(b/308816245): extract all assigned variables, or track equal variables together
        node.leftOperand.resolveTrackedVariable()
          ?: runIf(node.operator == UastBinaryOperator.ASSIGN) {
            node.rightOperand.resolveTrackedVariable()
          }
      }
  }
}
