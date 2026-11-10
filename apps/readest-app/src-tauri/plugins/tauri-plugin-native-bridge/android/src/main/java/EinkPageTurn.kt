package com.readest.native_bridge

import android.util.Log
import android.view.Surface
import android.view.ViewTreeObserver
import android.webkit.WebView
import java.lang.reflect.Method

/** One selectable value for a page-turn setting, with its i18n label key. */
internal data class EinkPageTurnOption(val value: Int, val label: String)

/**
 * A panel that animates page turns itself. [isSupported] is a read-only probe;
 * [effectTypes], [speeds] and the defaults are the values it accepts and starts
 * with; [play] performs one turn on the given WebView.
 */
internal interface EinkPageTurnEffect {
    fun isSupported(): Boolean
    fun effectTypes(): List<EinkPageTurnOption>
    fun speeds(): List<EinkPageTurnOption>
    fun defaultEffectType(): Int
    fun defaultSpeed(): Int
    fun play(
        view: WebView,
        effectType: Int,
        forward: Boolean,
        rotation: Int,
        speed: Int,
    ): Boolean
}

/**
 * One-shot page-turn effects, tried in order until one claims the turn.
 *
 * The turn is played from the WebView's pre-draw pass, not from the JS caller:
 * the panel marker applies to exactly one update, and JS -> native work can
 * slip past a frame, which is how the first turn after a page load loses its
 * effect. Pending is consumed by the next draw and by that draw only.
 */
internal object EinkPageTurn {
    private const val TAG = "EinkPageTurn"

    private data class PendingTurn(
        val effect: EinkPageTurnEffect,
        val effectType: Int,
        val forward: Boolean,
        val rotation: Int,
        val speed: Int,
    )

    private val effects: List<EinkPageTurnEffect> = listOf(ZhangyuePageTurnEffect)

    private var pending: PendingTurn? = null
    private var attached: WebView? = null

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        val turn = pending
        if (turn != null) {
            pending = null
            attached?.let {
                turn.effect.play(it, turn.effectType, turn.forward, turn.rotation, turn.speed)
            }
        }
        true
    }

    /** Read-only: whether a panel effect can be marked here. */
    fun isSupported(): Boolean = provider() != null

    /** The effect types, speeds and defaults of the panel that handles turns. */
    fun effectTypes(): List<EinkPageTurnOption> = provider()?.effectTypes() ?: emptyList()

    fun speeds(): List<EinkPageTurnOption> = provider()?.speeds() ?: emptyList()

    fun defaultEffectType(): Int = provider()?.defaultEffectType() ?: 0

    fun defaultSpeed(): Int = provider()?.defaultSpeed() ?: 0

    /** Arm one page-turn effect for the next WebView draw. */
    fun arm(webView: WebView, effectType: Int, forward: Boolean, speed: Int): Boolean {
        return try {
            val effect = provider() ?: return false
            val rotation = webView.display?.rotation ?: Surface.ROTATION_0
            pending = PendingTurn(effect, effectType, forward, rotation, speed)
            attach(webView)
            true
        } catch (t: Throwable) {
            Log.d(TAG, "page-turn effect failed: ${t.message}")
            false
        }
    }

    fun dispose() {
        detach()
        pending = null
    }

    private fun attach(webView: WebView) {
        if (attached === webView) return
        detach()
        webView.viewTreeObserver.addOnPreDrawListener(preDraw)
        attached = webView
    }

    private fun detach() {
        val view = attached ?: return
        attached = null
        try {
            view.viewTreeObserver.removeOnPreDrawListener(preDraw)
        } catch (e: IllegalStateException) {
            // The webview was detached; its observer went away with it.
        }
    }

    private fun provider(): EinkPageTurnEffect? = try {
        effects.firstOrNull { it.isSupported() }
    } catch (t: Throwable) {
        null
    }
}

/**
 * iReader (zhangyue) panels play the turn themselves: `next-effect-type <code>`
 * tags the next panel update with one of four directions and the speed bits.
 * The code carries no style bit. "Waterfall" is the ripple direction set seen
 * one display rotation ahead, which makes the page flow bottom-to-top; it is
 * not a separate style the panel has to be configured with.
 */
private object ZhangyuePageTurnEffect : EinkPageTurnEffect {
    private const val TAG = "EinkPageTurn"

    private const val RIPPLE = 1
    private const val WATERFALL = 2

    // AnimationSpeed: FAST = 0, STANDARD = 1, SLOW = 2; code = effect | speed << 6.
    private const val STANDARD = 1

    // Ripple direction codes at Surface.ROTATION_0..3; z=false (right half /
    // forward turn) and z=true (left half / backward turn).
    private val FORWARD_CODES = intArrayOf(1, 4, 2, 3)
    private val BACKWARD_CODES = intArrayOf(2, 3, 1, 4)

    private val postCommand: Method? by lazy {
        try {
            Class.forName("android.eink.EPDCDevice")
                .getMethod("nativePostCommand", String::class.java)
        } catch (e: ClassNotFoundException) {
            Log.d(TAG, "iReader page-turn API unavailable: ${e.message}")
            null
        } catch (e: NoSuchMethodException) {
            Log.d(TAG, "iReader page-turn API unavailable: ${e.message}")
            null
        }
    }

    override fun isSupported(): Boolean = postCommand != null

    override fun effectTypes(): List<EinkPageTurnOption> = listOf(
        EinkPageTurnOption(RIPPLE, "Ripple"),
        EinkPageTurnOption(WATERFALL, "Waterfall"),
    )

    override fun speeds(): List<EinkPageTurnOption> = listOf(
        EinkPageTurnOption(0, "Fast"),
        EinkPageTurnOption(STANDARD, "Standard"),
        EinkPageTurnOption(2, "Slow"),
    )

    override fun defaultEffectType(): Int = RIPPLE

    override fun defaultSpeed(): Int = STANDARD

    override fun play(
        view: WebView,
        effectType: Int,
        forward: Boolean,
        rotation: Int,
        speed: Int,
    ): Boolean {
        val method = postCommand ?: return false
        val code = effectCode(effectType, forward, rotation, speed)
        return try {
            method.invoke(null, "next-effect-type $code")
            Log.d(TAG, "page-turn effect $code")
            true
        } catch (t: Throwable) {
            Log.d(TAG, "iReader page-turn mark failed: ${t.message}")
            false
        }
    }

    private fun effectCode(effectType: Int, forward: Boolean, rotation: Int, speed: Int): Int {
        val shift = if (effectType == WATERFALL) 1 else 0
        val effect = (if (forward) FORWARD_CODES else BACKWARD_CODES)[(rotation + shift) % 4]
        return effect or (speed shl 6)
    }
}
