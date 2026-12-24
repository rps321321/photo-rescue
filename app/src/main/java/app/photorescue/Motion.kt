package app.photorescue

import android.view.View
import android.view.animation.PathInterpolator

/**
 * Short movements that show where things went: a fast start and a soft landing, like a real object.
 * Only position, size and opacity change, which the graphics chip does without redrawing anything.
 * Nothing waits for these, and Android skips them when "Remove animations" is switched on.
 */
object Motion {
    private const val MILLIS = 260L
    private val land = PathInterpolator(0.2f, 0.9f, 0.3f, 1f)

    /** Comes from [dx], [dy] (dp) and [from] of its size to its normal place. */
    fun enter(view: View, dx: Float = 0f, dy: Float = 0f, from: Float = 1f) {
        val dp = view.resources.displayMetrics.density
        view.animate().cancel()
        view.alpha = 0f
        view.translationX = dx * dp
        view.translationY = dy * dp
        view.scaleX = from
        view.scaleY = from
        view.animate().alpha(1f).translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
            .setInterpolator(land).setDuration(MILLIS).withEndAction(null)
    }

    /** Fades away; showing the view again first cancels this. */
    fun leave(view: View) {
        view.animate().cancel()
        view.animate().alpha(0f).setInterpolator(land).setDuration(MILLIS / 2).withEndAction { view.visibility = View.GONE }
    }

    /** Shrinks [view], placed over [from], into the middle of [target], so a kept photo is seen going into the album. */
    fun flyInto(view: View, from: View, target: View, done: () -> Unit) {
        val a = IntArray(2).also(from::getLocationInWindow) // the new view itself has no size yet
        val b = IntArray(2).also(target::getLocationInWindow)
        view.animate().translationX(b[0] + target.width / 2f - a[0] - from.width / 2f)
            .translationY(b[1] + target.height / 2f - a[1] - from.height / 2f)
            .scaleX(0.08f).scaleY(0.08f).alpha(0.3f).setInterpolator(land).setDuration(MILLIS + 60).withEndAction(done)
    }

    fun scaleTo(view: View, size: Float) {
        view.animate().scaleX(size).scaleY(size).setInterpolator(land).setDuration(MILLIS / 2)
    }
}
