package spw.cue

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import androidx.compose.runtime.MutableState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import com.moriafly.salt.ui.popup.PopupState

// Both Steam previews report 1.21.0. Match the lambda captured by TrackLazyColumn,
// not the version or a global search for a list-shaped method.
internal enum class TrackListLayout(val count: Int, val decorator: Int, val selector: Int) {
    ORIGINAL(17, 2, 5),
    WITH_ROW_ACTIONS(19, 1, 6);

    val popup get() = selector + 5
    val pointer get() = count - 3

    fun matches(p: Array<Class<*>>, column: Array<Class<*>>): Boolean {
        if (p.size != count || column.size != 15 || p[0] != List::class.java ||
            p[decorator] != column[6] || p[selector] != column[2] ||
            p[3] != Function2::class.java || p[selector + 1] != Long::class.javaPrimitiveType ||
            p[selector + 2] != TextMeasurer::class.java || p[selector + 3] != TextStyle::class.java ||
            p[selector + 4] != Long::class.javaPrimitiveType || p[popup] != PopupState::class.java ||
            p[popup + 1] != MutableState::class.java || p[pointer - 1] != Boolean::class.javaPrimitiveType ||
            p[pointer + 1] != FocusRequester::class.java || !p.last().isInterface) return false
        return when (this) {
            ORIGINAL -> p[1] == Boolean::class.javaPrimitiveType
            WITH_ROW_ACTIONS -> p[2] == Function1::class.java && p[4] == Function2::class.java &&
                p[13] == Function3::class.java && p[14] == Function3::class.java
        }
    }

    fun acceptsAlbum(args: Array<Any?>, type: Class<*>): Boolean =
        args.size == count && type.isInstance(args[decorator]) && (this != ORIGINAL || args[1] == false)

    companion object {
        // Only called with a builder already checked by resolve.
        fun of(builder: Method) = entries.single { it.count == builder.parameterCount }

        fun resolve(list: Method, expected: TrackListLayout? = null): Method {
            val column = list.parameterTypes
            return checkNotNull(list.declaringClass.declaredMethods.singleOrNull { method ->
                Modifier.isPrivate(method.modifiers) && Modifier.isStatic(method.modifiers) &&
                    method.returnType == Unit::class.java && entries.any { (expected == null || it == expected) && it.matches(method.parameterTypes, column) }
            }) { "曲目列表构建器参数或返回类型不匹配，或候选不唯一" }
        }
    }
}
