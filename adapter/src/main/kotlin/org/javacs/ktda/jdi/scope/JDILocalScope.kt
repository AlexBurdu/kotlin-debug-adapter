package org.javacs.ktda.jdi.scope

import org.javacs.ktda.core.scope.VariableTreeNode
import com.sun.jdi.AbsentInformationException
import com.sun.jdi.ObjectReference
import com.sun.jdi.StackFrame
import com.sun.jdi.Value

class JDILocalScope(
	frame: StackFrame
) : VariableTreeNode {
	override val name: String = "Locals"
	override val childs: List<VariableTreeNode> = variablesIn(frame)

	private fun variablesIn(frame: StackFrame) = try {
		listOfNotNull(thisIn(frame)) + localsIn(frame)
	} catch (e: AbsentInformationException) { emptyList<JDIVariable>() }

	private fun localsIn(frame: StackFrame): List<JDIVariable> {
		val variables = frame.visibleVariables()
			.map { it to frame.getValue(it) }

		// In Kotlin coroutine state machines (invokeSuspend), local variables
		// may be null in JDI because the live values are stored in the
		// continuation's L$0, L$1, ... fields. Recover them by type matching.
		val continuationFields = continuationFieldValues(frame)
		if (continuationFields.isEmpty()) {
			return variables.map { (v, value) -> JDIVariable(v.name(), value) }
		}

		return variables.map { (v, value) ->
			val effective = if (value == null) {
				// Find a continuation field whose runtime type matches the declared type
				val typeName = v.typeName()
				continuationFields.firstOrNull { (_, fieldVal) ->
					fieldVal != null && fieldVal.type().name() == typeName
				}?.second
			} else value
			JDIVariable(v.name(), effective)
		}
	}

	/** Read L$0, L$1, ... fields from the continuation object (this) in invokeSuspend frames. */
	private fun continuationFieldValues(frame: StackFrame): List<Pair<String, Value?>> {
		val method = frame.location().method()
		if (method.name() != "invokeSuspend") return emptyList()

		val thisObj = try { frame.thisObject() } catch (e: IllegalStateException) { null }
			?: return emptyList()

		val refType = thisObj.referenceType()
		return refType.allFields()
			.filter { it.name().matches(Regex("L\\$\\d+")) }
			.sortedBy { it.name().removePrefix("L$").toIntOrNull() ?: 0 }
			.map { it.name() to (thisObj as ObjectReference).getValue(it) }
	}

	private fun thisIn(frame: StackFrame) = try {
		JDIVariable("this", frame.thisObject())
	} catch (e: IllegalStateException) { null }
}
