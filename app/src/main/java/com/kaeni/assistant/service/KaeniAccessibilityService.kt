package com.kaeni.assistant.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale

/**
 * Optional deeper control — OFF by default, always.
 *
 * This service does nothing at all until the user personally turns
 * «كائني» on in Android Settings → Accessibility. Android does not
 * let any app enable its own accessibility service, and this code
 * never tries to: there is no auto-enable, no settings shortcut
 * trick, and no background collection. Turning it off again in the
 * same Android settings screen stops it immediately.
 *
 * Privacy, plainly:
 * - [onAccessibilityEvent] is a deliberate no-op. Events are not
 *   recorded, logged, stored, or sent anywhere.
 * - Screen content is read only when a caller explicitly invokes
 *   [readScreenText] or [clickWhatsAppSend], only from the window
 *   currently on screen, and only on this phone.
 * - Nothing read here is saved to disk, written to a log, or sent
 *   to any server by this class. What a caller does with the
 *   returned text is the caller's responsibility — callers must
 *   treat it as private on-screen content and must not upload it.
 * - Password fields are always skipped by [readScreenText].
 * - [clickWhatsAppSend] refuses to act unless WhatsApp itself is
 *   the foreground app, so it can never press a «Send» button in
 *   some other app by mistake.
 *
 * The companion functions are safe to call when the service is off:
 * they simply return `false` / `""`. Call them from the main
 * thread, like other accessibility node-tree work.
 */
class KaeniAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Reached only after the user enabled the service by hand in
        // Android's Accessibility settings.
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: no collecting, logging, or reacting to
        // what happens on screen. Reading happens only on explicit
        // request through the companion functions below.
    }

    override fun onInterrupt() {
        // Nothing in progress to interrupt; this service never speaks
        // or acts on its own.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * Finds WhatsApp's send button in the current window and clicks
     * it. Returns true only if a click was actually performed.
     */
    private fun clickWhatsAppSendInternal(): Boolean {
        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return false

        // Every node we obtain, so each can be recycled exactly once.
        val obtained = mutableListOf(root)
        try {
            // Hard guard: only ever press send inside WhatsApp itself
            // (regular or Business), never in another app that also
            // happens to have a «Send» / «إرسال» button.
            if (root.packageName?.toString() !in WHATSAPP_PACKAGES) return false

            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.addLast(root)
            var visited = 0
            // First exact-label match, kept as a fallback while we
            // keep looking for the stronger view-id match.
            var labelMatch: AccessibilityNodeInfo? = null

            while (queue.isNotEmpty() && visited < MAX_NODES_CLICK) {
                val node = queue.removeFirst()
                visited++

                if (node.isVisibleToUser && node.isEnabled) {
                    if (isSendViewId(node)) {
                        if (clickNodeOrAncestor(node, obtained)) return true
                    } else if (labelMatch == null && isSendLabel(node)) {
                        labelMatch = node
                    }
                }

                for (i in 0 until node.childCount) {
                    val child = try {
                        node.getChild(i)
                    } catch (_: Exception) {
                        null
                    }
                    if (child != null) {
                        obtained.add(child)
                        queue.addLast(child)
                    }
                }
            }

            val fallback = labelMatch ?: return false
            return clickNodeOrAncestor(fallback, obtained)
        } catch (_: Exception) {
            return false
        } finally {
            recycleAll(obtained)
        }
    }

    /**
     * Collects the visible text of the current window, in reading
     * order, capped at [MAX_TEXT_CHARS] characters. On-device only:
     * the result is returned to the caller and kept nowhere else.
     */
    private fun readScreenTextInternal(): String {
        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return ""

        val obtained = mutableListOf(root)
        try {
            val result = StringBuilder()
            var lastLine: String? = null
            var visited = 0

            // Depth-first so lines come out in on-screen order.
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            while (stack.isNotEmpty() && visited < MAX_NODES_READ) {
                val node = stack.removeLast()
                visited++

                // Never read password fields, and only read what is
                // actually visible to the user right now.
                if (!node.isPassword && node.isVisibleToUser) {
                    val raw = node.text?.toString()?.takeIf { it.isNotBlank() }
                        ?: node.contentDescription?.toString()
                    val line = raw
                        ?.replace(WHITESPACE, " ")
                        ?.trim()
                        ?.take(MAX_LINE_CHARS)
                    if (!line.isNullOrEmpty() && line != lastLine) {
                        val separator = if (result.isEmpty()) 0 else 1
                        val room = MAX_TEXT_CHARS - result.length - separator
                        if (room <= 0) break
                        if (separator == 1) result.append('\n')
                        result.append(line.take(room))
                        lastLine = line
                        if (result.length >= MAX_TEXT_CHARS) break
                    }
                }

                // Push children reversed so they pop in original order.
                for (i in node.childCount - 1 downTo 0) {
                    val child = try {
                        node.getChild(i)
                    } catch (_: Exception) {
                        null
                    }
                    if (child != null) {
                        obtained.add(child)
                        stack.addLast(child)
                    }
                }
            }
            return result.toString()
        } catch (_: Exception) {
            return ""
        } finally {
            recycleAll(obtained)
        }
    }

    /** WhatsApp's send button carries view id `…:id/send`. */
    private fun isSendViewId(node: AccessibilityNodeInfo): Boolean =
        node.viewIdResourceName?.endsWith(":id/send") == true

    /**
     * Exact label match only («Send» / «إرسال» and the «send message»
     * variants) — a loose "contains send" could hit unrelated rows
     * like a contact named «Send …».
     */
    private fun isSendLabel(node: AccessibilityNodeInfo): Boolean {
        val labels = listOfNotNull(
            node.contentDescription?.toString(),
            node.text?.toString(),
        )
        return labels.any { label ->
            label.trim().trimEnd('.', '!', '…')
                .lowercase(Locale.ROOT) in SEND_LABELS
        }
    }

    /**
     * Clicks [node] if it is clickable, otherwise its nearest
     * clickable ancestor (the labelled icon often sits inside the
     * clickable button). At most a few hops up.
     */
    private fun clickNodeOrAncestor(
        node: AccessibilityNodeInfo,
        obtained: MutableList<AccessibilityNodeInfo>,
    ): Boolean {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops <= MAX_PARENT_HOPS) {
            if (current.isClickable && current.isEnabled && current.isVisibleToUser) {
                val clicked = try {
                    current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } catch (_: Exception) {
                    false
                }
                if (clicked) return true
            }
            val parent = try {
                current.parent
            } catch (_: Exception) {
                null
            }
            if (parent != null && obtained.none { it === parent }) {
                obtained.add(parent)
            }
            current = parent
            hops++
        }
        return false
    }

    companion object {
        /**
         * The running service, or null while it is off (the default).
         * Set by Android binding the service after the user enables
         * it in system settings; cleared on unbind/destroy.
         */
        @Volatile
        var instance: KaeniAccessibilityService? = null
            private set

        /** True only while the user has the service enabled in Android settings. */
        fun isEnabled(): Boolean = instance != null

        /**
         * Presses WhatsApp's send button if WhatsApp is in the
         * foreground and the button is on screen. False when the
         * service is off, WhatsApp is not foreground, or no send
         * button is found. Never types or edits the message itself.
         */
        fun clickWhatsAppSend(): Boolean =
            instance?.clickWhatsAppSendInternal() ?: false

        /**
         * Visible text of the current screen (max [MAX_TEXT_CHARS]
         * characters, password fields skipped), or "" when the
         * service is off. Read on this phone only; nothing is saved
         * or sent anywhere by this call.
         */
        fun readScreenText(): String =
            instance?.readScreenTextInternal() ?: ""

        private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

        private val SEND_LABELS = setOf(
            "send",
            "send message",
            "إرسال",
            "ارسال",
            "إرسال رسالة",
            "ارسال رسالة",
        )

        private val WHITESPACE = Regex("\\s+")

        /** Bounds so a huge/complex screen can never hang or flood a caller. */
        private const val MAX_NODES_CLICK = 2_000
        private const val MAX_NODES_READ = 1_500
        private const val MAX_TEXT_CHARS = 4_000
        private const val MAX_LINE_CHARS = 500
        private const val MAX_PARENT_HOPS = 3

        /**
         * Nodes must be recycled before API 33; from API 33 recycle()
         * is a deprecated no-op, so it is skipped there.
         */
        @Suppress("DEPRECATION")
        private fun recycleAll(nodes: List<AccessibilityNodeInfo>) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            val seen = Collections.newSetFromMap(
                IdentityHashMap<AccessibilityNodeInfo, Boolean>()
            )
            for (node in nodes) {
                if (seen.add(node)) {
                    try {
                        node.recycle()
                    } catch (_: Exception) {
                        // Already recycled by the system; nothing to do.
                    }
                }
            }
        }
    }
}
