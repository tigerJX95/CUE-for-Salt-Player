package spw.cue

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.coroutines.Continuation
import kotlin.coroutines.jvm.internal.CoroutineStackFrame

@OptIn(UnstableSpwWorkshopApi::class)
internal object NativeSongImport {
    internal class Binding(val worker: Method, val importResumes: Set<Method>) {
        private val importCallers = importResumes.mapTo(hashSetOf()) { it.declaringClass }

        fun beforeResume(call: MethodHookParam, onImported: (List<Any>) -> Unit) {
            if (call.isOriginalSkipped) return
            // The UI import's suspended repository call resumes with a boxed Result<List<Track>>.
            accept(call.args.firstOrNull(), onImported)
        }

        fun afterRepository(call: MethodHookParam, onImported: (List<Any>) -> Unit) {
            if (call.throwable != null || call.isOriginalSkipped || call.result !is Result<*>) return
            val frame = call.thisObject as? CoroutineStackFrame ?: return
            // Also cover a repository result returned synchronously without resuming the import frame.
            if (generateSequence(frame.callerFrame, CoroutineStackFrame::callerFrame)
                    .take(12).none { it.javaClass in importCallers }) return
            accept(call.result, onImported)
        }

        private fun accept(value: Any?, onImported: (List<Any>) -> Unit) {
            val result = (value as? Result<*>)?.getOrNull() as? List<*> ?: return
            val tracks = result.filterNotNull().filter(HostCatalog.track::isInstance)
            if (tracks.isNotEmpty()) onImported(tracks)
        }
    }

    fun resolve(): Binding {
        val owner = HostCatalog.owner("Failed to read drag data files")
        val completion = HostCatalog.tracedMethods("Failed to scan tracks").single {
            it.declaringClass == owner && it.parameterTypes.contentEquals(
                arrayOf(Any::class.java, Continuation::class.java)
            )
        }
        // The explicit import calls this bridge with the completed repository result.
        // The library scanner calls the repository directly and never enters the bridge.
        val bridge = owner.declaredMethods.single { method ->
            Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.contentEquals(arrayOf(owner, Any::class.java, Continuation::class.java)) &&
                HostCatalog.calls(method).singleOrNull()?.let(HostCatalog::resolve) == completion
        }
        val repo = "com/xuncorp/voxzen/service/RepoService"
        val callers = HostCatalog.callersOf(bridge).filter { it.name.startsWith(owner.name + "$") }
        val importResumes = mutableSetOf<Method>()
        val requests = mutableSetOf<Method>()
        for (caller in callers) {
            val resume = caller.declaredMethods.singleOrNull {
                it.name == "invokeSuspend" && it.parameterTypes.contentEquals(arrayOf(Any::class.java))
            } ?: continue
            val request = HostCatalog.calls(resume).singleOrNull {
                it.owner().asInternalName() == repo && it.name().stringValue().startsWith("addOrUpdateTracks-")
            } ?: continue
            importResumes.add(resume)
            requests.add(HostCatalog.resolve(request))
        }
        check(importResumes.isNotEmpty())
        val workerType = HostCatalog.calls(requests.single()).single {
            it.owner().asInternalName().startsWith(repo + "$") && it.name().stringValue() == "<init>" &&
                it.type().stringValue() == "(Ljava/util/List;Lkotlin/coroutines/Continuation;)V"
        }.let { HostCatalog.type(it.owner().asInternalName()) }
        return Binding(workerType.getDeclaredMethod("invokeSuspend", Any::class.java), importResumes)
    }

    fun install(onImported: (List<Any>) -> Unit): AutoCloseable {
        val binding = resolve()
        val registrar = WorkshopApi.hookRegistrar
        val hooks = mutableListOf<AutoCloseable>()
        try {
            for (resume in binding.importResumes) {
                hooks += registrar.hookMethod(
                    resume.declaringClass.name, resume.name, listOf(Any::class.java.name), 50
                ) { before { binding.beforeResume(it, onImported) } }
            }
            val worker = binding.worker
            hooks += registrar.hookMethod(
                worker.declaringClass.name, worker.name, listOf(Any::class.java.name), 50
            ) { after { binding.afterRepository(it, onImported) } }
        } catch (error: Throwable) {
            hooks.asReversed().forEach { runCatching { it.close() } }
            throw error
        }
        return AutoCloseable { hooks.asReversed().forEach { runCatching { it.close() } } }
    }
}
