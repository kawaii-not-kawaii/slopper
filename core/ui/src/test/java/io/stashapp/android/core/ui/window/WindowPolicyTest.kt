package io.stashapp.android.core.ui.window

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WindowPolicyTest {
    private val applied = mutableListOf<WindowState>()
    private val policy = WindowPolicy { applied += it }
    private val player = WindowRequest(Orientation.Landscape, keepScreenOn = true, immersive = true)

    @Test
    fun `starts in the default state`() {
        assertEquals(listOf(WindowState.Default), applied)
    }

    @Test
    fun `a request is applied and its removal restores the default`() {
        val a = Any()
        policy.put(a, player)
        assertEquals(WindowState.from(player), applied.last())
        policy.remove(a)
        assertEquals(WindowState.Default, applied.last())
    }

    @Test
    fun `overlapping players never leave the window stuck in landscape`() {
        // NavHost crossfade: B enters while A is still composed, then A leaves, then B leaves.
        val a = Any()
        val b = Any()
        policy.put(a, player)
        policy.put(b, player)
        policy.remove(a)
        assertEquals(WindowState.from(player), applied.last())
        policy.remove(b)
        assertEquals(WindowState.Default, applied.last())
    }

    @Test
    fun `newest request wins and updating an older one does not steal priority`() {
        val a = Any()
        val b = Any()
        policy.put(a, player)
        policy.put(b, player)
        policy.put(a, player.copy(orientation = Orientation.LockedToCurrent))
        assertEquals(WindowState.from(player), applied.last())
        policy.remove(b)
        assertEquals(Orientation.LockedToCurrent, applied.last().orientation)
    }

    @Test
    fun `updating the active request applies the change`() {
        val a = Any()
        policy.put(a, player)
        policy.put(a, player.copy(orientation = Orientation.LockedToCurrent))
        assertEquals(Orientation.LockedToCurrent, applied.last().orientation)
    }

    @Test
    fun `unchanged state is not re-applied`() {
        val a = Any()
        policy.put(a, player)
        policy.put(a, player)
        policy.remove(Any())
        assertEquals(2, applied.size)
    }
}
