package dev.echonine.kite.scripting

import dev.echonine.kite.Kite
import dev.echonine.kite.scripting.configuration.KiteCompilationConfiguration
import dev.echonine.kite.scripting.configuration.KiteEvaluationConfiguration
import dev.echonine.kite.scripting.configuration.KiteScriptingHostConfiguration
import dev.echonine.kite.util.extensions.errorRich
import dev.echonine.kite.util.extensions.infoRich
import dev.echonine.kite.util.extensions.warnRich
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.kyori.adventure.text.logger.slf4j.ComponentLogger
import org.jetbrains.annotations.Unmodifiable
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.script.experimental.api.CompiledScript
import kotlin.script.experimental.api.ResultValue
import kotlin.script.experimental.api.ResultWithDiagnostics
import kotlin.script.experimental.api.ScriptEvaluationConfiguration
import kotlin.script.experimental.api.ScriptCompilationConfiguration
import kotlin.script.experimental.api.ScriptDiagnostic.Severity
import kotlin.script.experimental.api.asSuccess
import kotlin.script.experimental.api.displayName
import kotlin.script.experimental.api.implicitReceivers
import kotlin.script.experimental.api.importScripts
import kotlin.script.experimental.api.providedProperties
import kotlin.script.experimental.api.refineConfiguration
import kotlin.script.experimental.api.with
import kotlin.script.experimental.host.FileScriptSource
import kotlin.script.experimental.jvm.baseClassLoader
import kotlin.script.experimental.jvm.jvm
import kotlin.script.experimental.jvmhost.BasicJvmScriptingHost
import kotlin.time.measureTime
import kotlin.time.measureTimedValue

internal class ScriptManager(val plugin: Kite) {
    private val logger = ComponentLogger.logger("Kite")
    // Accessed from the global region thread, command coroutines and tab completion at the same time.
    private val loadedScripts = ConcurrentHashMap<String, ScriptContext>()
    private val scriptingHost = BasicJvmScriptingHost(KiteScriptingHostConfiguration)

    /**
     * Returns an unmodifiable view of all loaded scripts.
     */
    fun getLoadedScripts(): @Unmodifiable Map<String, ScriptContext> = loadedScripts.toSortedMap()

    /**
     * Returns true if a script with the specified name is currently loaded.
     */
    fun isScriptLoaded(name: String): Boolean = loadedScripts.containsKey(name)

    /**
     * Collects all available script files to a list and returns it.
     */
    fun gatherAvailableScriptFiles(warnDuplicates: Boolean = false): List<ScriptHolder> {
        // Creating scripts directory in case it does not exist.
        Kite.Structure.SCRIPTS_DIR.mkdirs()
        // Collecting scripts from the scripts directory and all of its sub-folders.
        return ScriptHolder.gatherAll(Kite.Structure.SCRIPTS_DIR) { kept, skipped ->
            if (warnDuplicates)
                logger.warnRich("Two scripts are named <yellow>${kept.name}</yellow>: using <yellow>${relative(kept.entryPoint)}</yellow>, ignoring <yellow>${relative(skipped.entryPoint)}</yellow>. Rename one of them.")
        }
    }

    private fun relative(file: java.io.File): String =
        runCatching { file.relativeTo(Kite.Structure.SCRIPTS_DIR).path }.getOrDefault(file.path)

    /**
     * Compiles and loads all available scripts.
     */
    fun loadAll() {
        val scriptHolders = gatherAvailableScriptFiles(warnDuplicates = true)
        logger.infoRich("Compiling <yellow>${scriptHolders.size} <reset>script(s)...")
        val (compiledScripts, elapsedCompilationTime) = measureTimedValue {
            runBlocking {
                // One script failing in an unexpected way must not stop every script after it from loading.
                scriptHolders.mapNotNull { holder ->
                    try {
                        compileScriptAsync(holder)
                    } catch (e: Exception) {
                        logCompileException(holder.name, e)
                        null
                    }
                }
            }
        }
        logger.infoRich("Successfully compiled <yellow>${compiledScripts.size} <reset>out of total <yellow>${scriptHolders.size}<reset> scripts. Loading them now...")
        // Loading compiled scripts.
        val elapsedExecutionTime = measureTime {
            for (script in compiledScripts) try {
                script.runOnLoad()
                loadedScripts[script.name] = script
            } catch (thr: Throwable) {
                script.cleanup()
                logger.errorRich("Script <yellow>${script.name}</yellow> thrown error(s) during evaluation:", thr)
            }
        }
        logger.infoRich("Successfully loaded <yellow>${loadedScripts.size} <reset>out of total <yellow>${compiledScripts.size}<reset> scripts.")
        logger.infoRich("(Compilation: <yellow>${elapsedCompilationTime.inWholeMilliseconds}ms</yellow>, Execution: <yellow>${elapsedExecutionTime.inWholeMilliseconds}ms</yellow>)")
    }

    /** A compiled, not yet evaluated script. */
    private class PreparedScript(
        val holder: ScriptHolder,
        val context: ScriptContext,
        val compiled: CompiledScript,
        val evaluationConfiguration: ScriptEvaluationConfiguration
    )

    /**
     * Compiles and evaluates script backed by the specified [ScriptHolder] instance and returns the result.
     * In case compilation or evaluation fails, a `null` is returned instead.
     */
    private suspend fun compileScriptAsync(holder: ScriptHolder): ScriptContext? =
        compileOnlyAsync(holder)?.let { evaluateAsync(it) }

    /**
     * Compiles (but does not run) script backed by the specified [ScriptHolder] instance.
     * In case compilation fails, diagnostics are logged and a `null` is returned instead.
     */
    private suspend fun compileOnlyAsync(holder: ScriptHolder): PreparedScript? = withContext(Dispatchers.IO) {
        // Creating a new instance of ScriptContext. Name of the script either file name with no extensions or script's folder name.
        val script = ScriptContext(holder.name, holder.entryPoint)
        val wasCacheInvalidated = AtomicBoolean(false)
        // Creating CompilationConfiguration based on KiteCompilationConfiguration template.
        val compilationConfiguration = KiteCompilationConfiguration.with {
            displayName(script.name)
            refineConfiguration {
                beforeCompiling { context ->
                    return@beforeCompiling ScriptCompilationConfiguration(context.compilationConfiguration) {
                        runBlocking {
                            // Invalidating the cache. We need to make sure it will be triggered only once, for the main script.
                            // Imports cache will then be populated with new entries in the next step.
                            // Since this callback runs for *all* scripts - including @Import-ed ones - imports will be included recursively.
                            if (wasCacheInvalidated.get() == false) {
                                Kite.IMPORTS_CACHE!!.invalidate(script.name)
                                wasCacheInvalidated.set(true)
                            }
                            // Getting all imported scripts added to the configuration via annotation processor.
                            val imports = context.compilationConfiguration[ScriptCompilationConfiguration.importScripts]
                            // Writing non-empty imported script paths to the imports cache.
                            imports?.mapNotNull { (it as? FileScriptSource)?.file?.canonicalPath }?.also {
                                Kite.IMPORTS_CACHE?.append(script.name, it)
                            }
                        }
                    }.asSuccess()
                }
            }
        }
        // Building a classloader that includes any JARs downloaded into the per-script libs directory.
        val dependencies = Kite.Structure.CACHE_DIR.resolve(script.name).resolve("libs").walkTopDown()
            .filter { it.isFile && it.extension == "jar" }
            .map { it.toURI().toURL() }
            .toList()
        val classLoader = if (dependencies.isEmpty() == false) URLClassLoader(dependencies.toTypedArray(), Kite::class.java.classLoader) else Kite::class.java.classLoader
        // Creating EvaluationConfiguration based on KiteEvaluationConfiguration template.
        val evaluationConfiguration = KiteEvaluationConfiguration.with {
            jvm {
                baseClassLoader(classLoader)
            }
            implicitReceivers(script)
            providedProperties(mapOf(
                "plugin" to plugin,
                "server" to plugin.server
            ))
        }
        // Compiling the script. Measure operation time to verify cache performance.
        val (compiledScript, elapsedTime) = measureTimedValue {
            scriptingHost.compiler(FileScriptSource(holder.entryPoint), compilationConfiguration)
        }
        // Logging message after *failed* compilation, but before diagnostics.
        if (compiledScript is ResultWithDiagnostics.Failure) {
            val errorCount = compiledScript.reports.count { it.severity == Severity.FATAL || it.severity == Severity.ERROR }
            logger.errorRich("Script <yellow>${holder.name}</yellow> reported <yellow>$errorCount</yellow> error(s) during compilation:")
        }
        // Logging diagnostics to the console.
        compiledScript.reports.forEach {
            val message = "<yellow>(${script.name}, ${it.sourcePath?.substringAfterLast("/")}, line ${it.location?.start?.line ?: "???"}, col ${it.location?.start?.col ?: "???"})</yellow> ${it.message}"
            when (it.severity) {
                Severity.INFO -> logger.infoRich(message)
                Severity.WARNING -> logger.warnRich(message)
                Severity.ERROR,
                Severity.FATAL -> logger.errorRich(message)
                else -> {}
            }
        }
        // Logging message after *successful* compilation, and after diagnostics.
        if (compiledScript is ResultWithDiagnostics.Success) {
            if (!wasCacheInvalidated.get()) {
                logger.infoRich("Compiled <yellow>${holder.name}</yellow> from cache in <yellow>${elapsedTime.inWholeMilliseconds}ms</yellow>.")
            } else {
                logger.infoRich("Compiled <yellow>${holder.name}</yellow> in <yellow>${elapsedTime.inWholeMilliseconds}ms</yellow>.")
            }
        }
        // Returning the compiled script if compilation was successful, or null otherwise.
        val compiled = (compiledScript as? ResultWithDiagnostics.Success)?.value ?: return@withContext null
        return@withContext PreparedScript(holder, script, compiled, evaluationConfiguration)
    }

    /**
     * Runs the top-level code of a compiled script. If that code throws, the error is logged, anything
     * the script already registered (e.g. event listeners) is cleaned up and `null` is returned.
     * (Previously such errors were silently swallowed and the script counted as loaded, half set up.)
     */
    private suspend fun evaluateAsync(prepared: PreparedScript): ScriptContext? = withContext(Dispatchers.IO) {
        val result = scriptingHost.evaluator(prepared.compiled, prepared.evaluationConfiguration)
        result.reports.filter { it.severity == Severity.ERROR || it.severity == Severity.FATAL }.forEach {
            logger.errorRich("<yellow>(${prepared.holder.name})</yellow> ${it.message}", it.exception)
        }
        val returnValue = (result as? ResultWithDiagnostics.Success)?.value?.returnValue
        if (result is ResultWithDiagnostics.Failure || returnValue is ResultValue.Error) {
            if (returnValue is ResultValue.Error)
                logger.errorRich("Script <yellow>${prepared.holder.name}</yellow> thrown error(s) while starting:", returnValue.error)
            runCatching { prepared.context.cleanup() }
            return@withContext null
        }
        return@withContext prepared.context
    }

    /**
     * Compiles and loads a script with the specified name.
     * Name must be either the script's file name or a name of a directory containing a `main.kite.kts` file.
     */
    suspend fun load(name: String): Boolean {
        // Finding script by the specified name. Returning false if not found.
        val holder = ScriptHolder.fromName(name, Kite.Structure.SCRIPTS_DIR) ?: return false
        // Returning false if already loaded.
        if (loadedScripts.containsKey(holder.name))
            return false
        // Loading the script.
        return load(holder)
    }

    // Compiles and loads specified script holder.
    private suspend fun load(holder: ScriptHolder): Boolean {
        val script = try {
            compileScriptAsync(holder)
        } catch (e: Exception) {
            logCompileException(holder.name, e)
            null
        } ?: return false
        return activate(script)
    }

    /** Result of [reload]. */
    enum class ReloadResult { RELOADED, NOT_FOUND, COMPILE_FAILED, FAILED }

    /**
     * Reloads a script safely: the new version is compiled FIRST, and only if it compiles is the old
     * version unloaded and the new one started. A script with a typo therefore keeps running its old
     * version instead of going offline. Also loads the script if it was not loaded before.
     */
    suspend fun reload(name: String): ReloadResult {
        val holder = ScriptHolder.fromName(name, Kite.Structure.SCRIPTS_DIR) ?: return ReloadResult.NOT_FOUND
        val prepared = try {
            compileOnlyAsync(holder)
        } catch (e: Exception) {
            logCompileException(holder.name, e)
            null
        } ?: return ReloadResult.COMPILE_FAILED
        loadedScripts[holder.name]?.let { unload(it) }
        val script = evaluateAsync(prepared) ?: return ReloadResult.FAILED
        return if (activate(script)) ReloadResult.RELOADED else ReloadResult.FAILED
    }

    // Registers a compiled and evaluated script's commands and runs its onLoad callbacks on the global region.
    private suspend fun activate(script: ScriptContext): Boolean = suspendCancellableCoroutine { coroutine ->
        plugin.server.globalRegionScheduler.execute(plugin) {
            try {
                script.runOnLoad()
                loadedScripts[script.name] = script
                logger.infoRich("Script <yellow>${script.name}</yellow> has been successfully loaded.")
                coroutine.resume(true)
            } catch (thr: Throwable) {
                script.cleanup()
                logger.errorRich("Script <yellow>${script.name}</yellow> thrown error(s) during evaluation:", thr)
            } finally {
                if (!coroutine.isCompleted)
                    coroutine.resume(false)
            }
        }
    }

    private fun logCompileException(name: String, e: Exception) {
        logger.errorRich("Script <yellow>$name</yellow> reported errors during compilation.")
        logger.errorRich("  (1) ${e.javaClass.name}: ${e.message}")
        if (e.cause != null)
            logger.errorRich("  (2) ${e.cause!!.javaClass.name}: ${e.cause!!.message}")
    }

    /**
     * Unloads a specified script by its name. Returns `false` if no such script is currently loaded.
     */
    suspend fun unload(name: String, useGlobalRegionScheduler: Boolean = true): Boolean {
        return loadedScripts[name]?.let {
            return unload(it, useGlobalRegionScheduler)
        } ?: false
    }

    // Unloads specified script by its context.
    private suspend fun unload(script: ScriptContext, useGlobalRegionScheduler: Boolean = true): Boolean = suspendCancellableCoroutine { coroutine ->
        wrapTask(useGlobalRegionScheduler) {
            try {
                script.runOnUnload()
            } catch (thr: Throwable) {
                logger.errorRich("Script <yellow>${script.name}</yellow> thrown error(s) during unload:", thr)
            }
            script.cleanup()
            loadedScripts.remove(script.name)
            // Resuming the coroutine.
            coroutine.resume(true)
        }
    }

    private fun wrapTask(useGlobalRegionScheduler: Boolean, func: () -> Any) {
        if (!useGlobalRegionScheduler)
            func.invoke()
        else plugin.server.globalRegionScheduler.execute(plugin) {
            func.invoke()
        }
    }

}
