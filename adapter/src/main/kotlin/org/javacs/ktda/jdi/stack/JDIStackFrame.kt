package org.javacs.ktda.jdi.stack

import org.javacs.kt.LOG
import org.javacs.ktda.core.Position
import org.javacs.ktda.core.completion.CompletionItem
import org.javacs.ktda.core.completion.CompletionItemType
import org.javacs.ktda.core.scope.VariableTreeNode
import org.javacs.ktda.core.stack.StackFrame
import org.javacs.ktda.jdi.JDISessionContext
import org.javacs.ktda.jdi.scope.JDILocalScope
import org.javacs.ktda.jdi.scope.JDIVariable
import org.javacs.ktda.util.KotlinDAException
import com.sun.jdi.InvalidStackFrameException
import com.sun.jdi.InvocationException
import com.sun.jdi.ObjectReference
import com.sun.jdi.ClassType
import com.sun.jdi.InterfaceType
import com.sun.jdi.Value
import com.sun.jdi.Method
import com.sun.jdi.StringReference
import com.sun.jdi.IntegerValue
import com.sun.jdi.LongValue
import com.sun.jdi.BooleanValue
import com.sun.jdi.FloatValue
import com.sun.jdi.DoubleValue

class JDIStackFrame(
	private val jdiFrame: com.sun.jdi.StackFrame,
	context: JDISessionContext
) : StackFrame {
	private val location = jdiFrame.location()
	// Cache the thread separately: invoking methods via JDI temporarily resumes
	// the thread, which invalidates the cached StackFrame object. We still need
	// a valid ThreadReference to drive subsequent invokeMethod calls.
	private val jdiThread: com.sun.jdi.ThreadReference = jdiFrame.thread()
	override val name: String = location.method()?.name() ?: "Unknown"
	override val position: Position? = context.positionOf(location)
	override val scopes: List<VariableTreeNode> by lazy {
		try {
			listOf(JDILocalScope(jdiFrame))
		} catch (e: InvalidStackFrameException) {
			LOG.warn("Could not fetch scopes, invalid stack frame: {}", e.message)
			emptyList<VariableTreeNode>()
		}
	}

	private val variables by lazy { scopes.flatMap { it.childs ?: emptyList() } }

	private fun evaluateQualified(qualName: List<String>, scopeVariables: List<VariableTreeNode> = variables): VariableTreeNode? =
		qualName.firstOrNull().let { qual ->
			val rest = qualName.drop(1)
			scopeVariables
				.filter { it.name == qual }
				.mapNotNull { if (rest.isEmpty()) it else evaluateQualified(rest, it.childs ?: emptyList()) }
				.firstOrNull()
		}

	private fun completeQualified(qualName: List<String>, scopeVariables: List<VariableTreeNode> = variables): List<CompletionItem> =
		qualName.firstOrNull()?.let { qual ->
			val rest = qualName.drop(1)
			scopeVariables
				.filter { it.name == qual }
				.flatMap { completeQualified(rest, it.childs ?: emptyList()) }
				.takeIf { it.isNotEmpty() }
				?: scopeVariables
					.takeIf { rest.isEmpty() }
					?.filter { it.name.startsWith(qual) }
					?.map { CompletionItem(it.name, CompletionItemType.VARIABLE) }
		}.orEmpty()

	private fun parseQualified(expression: String): List<String> = expression.split(".")

	override fun evaluate(expression: String): VariableTreeNode? {
		// Try method invocation first (e.g. "repository.getById(123)")
		tryEvaluateWithMethodCalls(expression)?.let { return it }

		// Fall back to qualified field lookup
		val qualified = parseQualified(expression)
		return resolveQualified(qualified)
	}

	// Resolve a qualified name through every place a Kotlin source identifier
	// might live at this stack frame: locals, fields of `this`, and — crucially
	// for code inside `runTest { ... }` and other suspend lambdas — fields
	// captured on `this` from the enclosing class. The continuation/SuspendLambda
	// object is the JDI `this` inside `invokeSuspend`, and the original outer
	// instance (e.g. the @Test class) is reachable only via a synthetic field
	// like `this$0` on the lambda. Without walking those, hovers like `account`
	// (a property on the test class) come back as <not found in scope>.
	private fun resolveQualified(qualified: List<String>): VariableTreeNode? {
		evaluateQualified(qualified)?.let { return it }
		evaluateQualified(listOf("this") + qualified)?.let { return it }
		return evaluateInCapturedOuters(qualified)
	}

	// Walk fields of `this` whose runtime value is an ObjectReference and try
	// resolving the qualified name against each one's children. We limit depth
	// to avoid blowing up on cyclic graphs; depth 2 is enough to hop from a
	// suspend lambda → outer test class, or lambda → outer lambda → enclosing
	// class. Skip self-references and primitive boxes to keep the search tight.
	private fun evaluateInCapturedOuters(qualified: List<String>, maxDepth: Int = 2): VariableTreeNode? {
		val thisNode = variables.firstOrNull { it.name == "this" } ?: return null
		val thisVal = (thisNode as? JDIVariable)?.jdiValue as? ObjectReference ?: return null
		val visited = HashSet<Long>().apply { add(thisVal.uniqueID()) }
		return searchOuters(thisNode.childs ?: emptyList(), qualified, visited, maxDepth)
	}

	private fun searchOuters(
		fields: List<VariableTreeNode>,
		qualified: List<String>,
		visited: HashSet<Long>,
		depth: Int,
	): VariableTreeNode? {
		if (depth <= 0) return null
		for (field in fields) {
			val v = (field as? JDIVariable)?.jdiValue as? ObjectReference ?: continue
			if (!visited.add(v.uniqueID())) continue
			val children = field.childs ?: continue
			evaluateQualified(qualified, children)?.let { return it }
			searchOuters(children, qualified, visited, depth - 1)?.let { return it }
		}
		return null
	}

	// Parse and evaluate expressions containing method calls.
	// Supports chained field access and a single trailing method call:
	//   "obj.field.method(arg1, arg2)"
	// Arguments can be: integer/long literals, floating point, booleans,
	// quoted strings, "null", or variable names resolved from scope.
	//
	// Returns null when the expression isn't a method call (caller falls back
	// to qualified field lookup). Throws KotlinDAException for known failure
	// modes (suspend function, receiver null, invocation threw) so the DAP
	// eval handler can surface a useful message instead of "unknown".
	private fun tryEvaluateWithMethodCalls(expression: String): VariableTreeNode? {
		// Match: everything before the last "(", which is "receiver.method",
		// and everything inside the parens
		val parenIdx = expression.indexOf('(')
		if (parenIdx < 0) return null
		val closeParen = expression.lastIndexOf(')')
		if (closeParen < parenIdx) return null

		val beforeParen = expression.substring(0, parenIdx).trim()
		val argsStr = expression.substring(parenIdx + 1, closeParen).trim()

		// Split "receiver.field.method" into receiver path + method name
		val lastDot = beforeParen.lastIndexOf('.')
		val (receiverExpr, methodName) = if (lastDot >= 0) {
			beforeParen.substring(0, lastDot) to beforeParen.substring(lastDot + 1)
		} else {
			// No dot — method call on "this"
			"this" to beforeParen
		}

		// Resolve the receiver to a JDI ObjectReference
		val receiverNode = resolveQualified(parseQualified(receiverExpr))
			?: throw KotlinDAException("Receiver '$receiverExpr' not found in scope")

		val receiverValue = (receiverNode as? JDIVariable)?.jdiValue
			?: throw KotlinDAException("Receiver '$receiverExpr' is null")
		val receiverObj = receiverValue as? ObjectReference
			?: throw KotlinDAException("Receiver '$receiverExpr' is a primitive (${receiverValue.type().name()}); method invocation requires an object")

		// Parse arguments
		val argValues = if (argsStr.isEmpty()) {
			emptyList()
		} else {
			argsStr.split(",").map { parseArgValue(it.trim()) }
		}

		return invokeMethod(receiverObj, methodName, argValues)
	}

	// Parse a single argument literal or resolve it as a variable name.
	private fun parseArgValue(arg: String): Value? {
		val vm = jdiThread.virtualMachine()
		return when {
			arg == "null" -> null
			arg == "true" -> vm.mirrorOf(true)
			arg == "false" -> vm.mirrorOf(false)
			arg.startsWith("\"") && arg.endsWith("\"") ->
				vm.mirrorOf(arg.substring(1, arg.length - 1))
			arg.endsWith("L") || arg.endsWith("l") ->
				arg.dropLast(1).toLongOrNull()?.let { vm.mirrorOf(it) }
			arg.contains(".") ->
				arg.toDoubleOrNull()?.let { vm.mirrorOf(it) }
					?: resolveArgAsVariable(arg)
			arg.toIntOrNull() != null -> vm.mirrorOf(arg.toInt())
			arg.toLongOrNull() != null -> vm.mirrorOf(arg.toLong())
			else -> resolveArgAsVariable(arg)
		}
	}

	private fun resolveArgAsVariable(expr: String): Value? {
		val node = resolveQualified(parseQualified(expr))
		return (node as? JDIVariable)?.jdiValue
	}

	// Invoke a method on a JDI ObjectReference by name, matching argument count.
	// Throws KotlinDAException with a descriptive message when invocation can't
	// proceed (no method, suspend function, target threw an exception, etc.).
	private fun invokeMethod(obj: ObjectReference, methodName: String, args: List<Value?>): JDIVariable {
		val refType = obj.referenceType()
		val thread = jdiThread

		val byName = (refType.methodsByName(methodName) + refType.allMethods().filter { it.name() == methodName })
			.distinct()
			.filter { !it.isAbstract }

		if (byName.isEmpty()) {
			throw KotlinDAException("Method '$methodName' not found on ${refType.name()}")
		}

		val exact = byName.firstOrNull { it.argumentTypeNames().size == args.size }
		if (exact != null) {
			return try {
				val result = obj.invokeMethod(thread, exact, args, ObjectReference.INVOKE_SINGLE_THREADED)
				JDIVariable(methodName, result)
			} catch (e: InvocationException) {
				throw KotlinDAException(formatInvocationException(e))
			} catch (e: Exception) {
				throw KotlinDAException("Invocation of '$methodName' failed: ${e.javaClass.simpleName}${e.message?.let { ": $it" } ?: ""}")
			}
		}

		// Detect suspend functions: JVM signature has an extra trailing
		// kotlin.coroutines.Continuation parameter, so arity is args.size + 1.
		val suspendMatch = byName.firstOrNull {
			it.argumentTypeNames().size == args.size + 1
				&& it.argumentTypeNames().last() == "kotlin.coroutines.Continuation"
		}
		if (suspendMatch != null) {
			return invokeSuspendMethod(obj, methodName, suspendMatch, args)
		}

		val available = byName.joinToString(", ") {
			"$methodName(${it.argumentTypeNames().joinToString(", ")})"
		}
		throw KotlinDAException("No '$methodName' overload taking ${args.size} argument(s). Available: $available")
	}

	// Invoke a suspend function's JVM bridge with a null continuation. Works for
	// the common test-time case where the function (or its mock) returns
	// synchronously without ever touching the continuation. If the function
	// actually suspends, the JVM returns the kotlin COROUTINE_SUSPENDED
	// sentinel — we detect that and report it instead of returning nonsense.
	private fun invokeSuspendMethod(
		obj: ObjectReference,
		methodName: String,
		method: Method,
		args: List<Value?>,
	): JDIVariable {
		val thread = jdiThread
		val argsWithCont: List<Value?> = args + listOf<Value?>(null)
		val result = try {
			obj.invokeMethod(thread, method, argsWithCont, ObjectReference.INVOKE_SINGLE_THREADED)
		} catch (e: InvocationException) {
			val excType = e.exception().referenceType().name()
			// NPE here almost always means the function actually called into
			// continuation.resume(...) and we passed null. Surface a useful hint
			// instead of leaking the raw NPE.
			if (excType == "java.lang.NullPointerException" || excType == "kotlin.KotlinNullPointerException") {
				throw KotlinDAException(
					"Cannot evaluate '$methodName': it is a suspend function that actually suspends (or its mock invoked the continuation). " +
						"JDI cannot drive the coroutine machinery from the debugger."
				)
			}
			throw KotlinDAException(formatInvocationException(e))
		} catch (e: Exception) {
			throw KotlinDAException("Invocation of '$methodName' failed: ${e.javaClass.simpleName}${e.message?.let { ": $it" } ?: ""}")
		}

		if (isCoroutineSuspendedSentinel(result)) {
			throw KotlinDAException(
				"'$methodName' suspended without producing a value — the function awaited an asynchronous result, " +
					"which JDI cannot drive forward from a paused debugger."
			)
		}
		return JDIVariable(methodName, result)
	}

	private fun isCoroutineSuspendedSentinel(value: Value?): Boolean {
		val obj = value as? ObjectReference ?: return false
		val typeName = obj.referenceType().name()
		// The sentinel is the singleton enum constant
		// kotlin.coroutines.intrinsics.CoroutineSingletons.COROUTINE_SUSPENDED.
		return typeName == "kotlin.coroutines.intrinsics.CoroutineSingletons"
	}

	// Pull the message off the thrown exception object so the user sees the
	// real cause (e.g. "java.lang.IllegalArgumentException: id must be > 0").
	private fun formatInvocationException(e: InvocationException): String {
		val excObj = e.exception()
		val typeName = excObj.referenceType().name()
		val msg = try {
			val msgField = excObj.referenceType().allFields().firstOrNull { it.name() == "detailMessage" }
			msgField?.let { (excObj.getValue(it) as? StringReference)?.value() }
		} catch (_: Exception) { null }
		return "Method threw $typeName${msg?.let { ": $it" } ?: ""}"
	}

	override fun completions(expression: String): List<CompletionItem> {
		val qualified = parseQualified(expression)
		return completeQualified(qualified) + completeQualified(listOf("this") + qualified)
	}
}
