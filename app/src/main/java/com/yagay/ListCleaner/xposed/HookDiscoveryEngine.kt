package com.yagay.ListCleaner.xposed

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Bounded discovery over explicitly selected framework/OEM class names.
 * No blanket hooking: the adapter must verify the semantic signature.
 */
internal object HookDiscoveryEngine {
    data class Result(val resolvedClasses: Int, val candidates: Int, val installed: Int,
                      val missing: List<String>, val failed: List<String>)

    fun hookable(method: Method): Boolean =
        !Modifier.isAbstract(method.modifiers) && !method.declaringClass.isInterface

    fun methods(type: Class<*>): Sequence<Method> =
        generateSequence(type as Class<*>?) { it.superclass }
            .flatMap { clazz -> runCatching { clazz.declaredMethods.asSequence() }.getOrDefault(emptySequence()) }
            .filter(::hookable)
            .distinctBy(Method::toGenericString)

    fun install(loader: ClassLoader, names: Iterable<String>, matches: (Method) -> Boolean,
                installer: (Method) -> Boolean): Result {
        val seen = hashSetOf<Method>()
        val missing = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var resolved = 0
        var candidates = 0
        var installed = 0
        names.distinct().forEach classLoop@ { name ->
            val type = runCatching { Class.forName(name, false, loader) }.getOrElse {
                missing += "$name:${it.javaClass.simpleName}"
                return@classLoop
            }
            resolved++
            methods(type).forEach methodLoop@ { method ->
                if (!seen.add(method) || !runCatching { matches(method) }.getOrDefault(false)) return@methodLoop
                candidates++
                try {
                    if (installer(method)) installed++
                } catch (failure: Exception) {
                    failed += "${method.name}:${failure.javaClass.simpleName}"
                } catch (failure: LinkageError) {
                    failed += "${method.name}:${failure.javaClass.simpleName}"
                }
            }
        }
        return Result(resolved, candidates, installed, missing, failed)
    }
}
