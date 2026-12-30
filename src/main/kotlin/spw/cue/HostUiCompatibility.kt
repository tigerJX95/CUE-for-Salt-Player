package spw.cue

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.Modifier as UiModifier
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

/** Gate shared UI hooks before registering anything. Individual hooks still check their own ABI. */
internal object HostUiCompatibility {
    private const val SCREEN = "TrackScreen (TrackScreen.kt:"
    private const val COLUMN = "TrackLazyColumn (TrackLazyColumn.kt:"
    data class Binding(val column: Method, val builder: Method, val known: Boolean)
    data class Verdict(val binding: Binding?, val report: String)

    val verdict by lazy { inspect(true) }

    fun requireBinding(): Binding = checkNotNull(verdict.binding) { verdict.report }

    private fun fingerprint(owner: Class<*>): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(HostCatalog.classBytes(owner))
    )

    private fun profile(key: String): TrackListLayout? {
        val profiles = Properties()
        HostUiCompatibility::class.java.getResourceAsStream("ui-profiles.properties")?.use { profiles.load(it) }
        return TrackListLayout.entries.singleOrNull { it.name == profiles.getProperty(key) }
    }

    fun <T> unique(label: String, matches: List<T>): T = checkNotNull(matches.singleOrNull()) {
        "$label 候选=${matches.size}，需要唯一匹配"
    }

    fun inspect(useProfiles: Boolean): Verdict {
        var stage = "曲目列表入口"
        var id = ""
        try {
            val screen = HostCatalog.type(unique("TrackScreen", HostCatalog.candidates(SCREEN)))
            val owner = HostCatalog.type(unique("TrackLazyColumn", HostCatalog.candidates(COLUMN)))
            stage = "界面指纹"
            val a = fingerprint(screen)
            val b = fingerprint(owner)
            id = " · ${a.take(10)}/${b.take(10)}"
            val expected = if (useProfiles) profile("$a.$b") else null
            stage = "TrackLazyColumn 参数及返回类型"
            val composer = HostCatalog.type("androidx.compose.runtime.Composer")
            val column = unique(stage, owner.declaredMethods.filter { m ->
                val p = m.parameterTypes
                Modifier.isPublic(m.modifiers) && Modifier.isStatic(m.modifiers) &&
                    m.returnType == Void.TYPE && p.size == 15 && p[0] == List::class.java &&
                    p[1] == UiModifier::class.java && (3..5).all { p[it] == Boolean::class.javaPrimitiveType } &&
                    p[7] == Function2::class.java && p[10] == PaddingValues::class.java && p[11] == composer &&
                    (12..14).all { p[it] == Int::class.javaPrimitiveType }
            })
            stage = "曲目列表构建器"
            val builder = TrackListLayout.resolve(column, expected)
            if (expected == null) {
                stage = "曲目分组类型"
                val groups = column.genericParameterTypes.first() as? ParameterizedType
                val group = groups?.actualTypeArguments?.singleOrNull() as? ParameterizedType
                check(group?.actualTypeArguments?.lastOrNull() == HostCatalog.track) { "分组元素不是宿主 Track" }
                stage = "TrackScreen → TrackLazyColumn"
                check(unique("TrackScreen 方法", HostCatalog.tracedMethods(SCREEN)).declaringClass == screen)
                check(unique("TrackLazyColumn 方法", HostCatalog.tracedMethods(COLUMN)) == column)
                HostCatalog.requireSingleCall(screen, column)
            }
            val path = if (expected != null) "已知指纹" else "未知指纹，签名与调用关系通过"
            return Verdict(Binding(column, builder, expected != null), "$path · ${TrackListLayout.of(builder)}$id")
        } catch (e: Exception) {
            val detail = if (e is IllegalStateException) e.message?.take(120) else null
            return Verdict(null, "保留原生绘制 · $stage · ${detail ?: e.javaClass.simpleName}$id")
        } catch (e: LinkageError) {
            return Verdict(null, "保留原生绘制 · $stage · ${e.javaClass.simpleName}$id")
        }
    }
}
