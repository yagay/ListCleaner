package com.yagay.ListCleaner.xposed

import org.junit.Assert.*
import org.junit.Test

class HookDiscoveryEngineTest {
    abstract class Parent {
        abstract fun candidate(): List<String>
        fun concrete(): List<String> = emptyList()
    }
    class Child : Parent() {
        override fun candidate(): List<String> = emptyList()
    }
    interface Contract {
        fun candidate(): List<String>
    }

    @Test fun findsOnlyConcreteMethodsAndDeduplicatesInheritedCandidates() {
        val installed = mutableListOf<String>()
        val result = HookDiscoveryEngine.install(Child::class.java.classLoader!!,
            listOf(Child::class.java.name, Parent::class.java.name, Contract::class.java.name, "missing.Type"),
            { it.name == "candidate" || it.name == "concrete" }) {
            installed += it.name
            true
        }
        assertEquals(3, result.resolvedClasses)
        assertEquals(2, result.candidates)
        assertEquals(2, result.installed)
        assertEquals(setOf("candidate", "concrete"), installed.toSet())
        assertEquals(1, result.missing.size)
    }

    @Test fun resolvedClassDoesNotImplyInstalledHook() {
        val result = HookDiscoveryEngine.install(Child::class.java.classLoader!!,
            listOf(Child::class.java.name), { it.name == "candidate" }) { false }
        assertEquals(1, result.candidates)
        assertEquals(0, result.installed)
    }
}
