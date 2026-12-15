package dev.coughlin.deathban.testutils

import dev.coughlin.deathban.manager.EventCaller
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Server
import org.bukkit.event.Event
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.RegisteredListener

/**
 * Bukkit's event dispatch without a server: listeners go into the events' real
 * [HandlerList]s, and a call runs them by priority through [RegisteredListener], which
 * skips `ignoreCancelled` listeners for a cancelled event, as Paper's plugin manager
 * does. [caller] is the plugin's own [EventCaller.bukkit] over a server whose thread is
 * the one that built this, so the plugin's main-thread check runs too.
 */
class TestEvents(
    private val mainThread: Thread = Thread.currentThread(),
) {
    private val owner = mockk<Plugin>(relaxed = true)

    /** Every event dispatched, in order. */
    val fired = mutableListOf<Event>()

    val server: Server =
        mockk(relaxed = true) {
            every { isPrimaryThread } answers { Thread.currentThread() == mainThread }
            every { pluginManager.callEvent(any()) } answers { dispatch(firstArg()) }
        }

    val caller: EventCaller = EventCaller.bukkit { server }

    fun dispatch(event: Event) {
        fired += event
        for (registered in event.handlers.registeredListeners) registered.callEvent(event)
    }

    /** Listens for [T] at [priority]; [handler] also learns which thread ran it. */
    inline fun <reified T : Event> listen(
        priority: EventPriority = EventPriority.NORMAL,
        ignoreCancelled: Boolean = false,
        noinline handler: (T) -> Unit,
    ) = listen(T::class.java, priority, ignoreCancelled, handler)

    fun <T : Event> listen(
        type: Class<T>,
        priority: EventPriority,
        ignoreCancelled: Boolean,
        handler: (T) -> Unit,
    ) {
        val handlers = type.getMethod("getHandlerList").invoke(null) as HandlerList
        val executor = EventExecutor { _, event -> if (type.isInstance(event)) handler(type.cast(event)) }
        handlers.register(RegisteredListener(object : Listener {}, executor, priority, owner, ignoreCancelled))
    }

    inline fun <reified T : Event> firedOf(): List<T> = fired.filterIsInstance<T>()

    /** Drops every listener this registered; call after each test. */
    fun clear() {
        HandlerList.unregisterAll(owner)
        fired.clear()
    }
}
