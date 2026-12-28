package com.najdev.snapvault.onboarding

/** An [OnboardingMemory] that keeps the flag in memory. */
class InMemoryOnboardingMemory(private var completed: Boolean = false) : OnboardingMemory {
    override fun isCompleted(): Boolean = completed
    override fun markCompleted() { completed = true }
}
