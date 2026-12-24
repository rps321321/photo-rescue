package app.photorescue.core

/** Simple measurements on packed ARGB pixels. */
object ImageCheck {
    /** Variance of the Laplacian: higher means more fine detail, so the steadiest frame of a burst scores highest. */
    fun sharpness(px: IntArray, w: Int, h: Int): Double {
        if (w < 3 || h < 3) return 0.0
        val luma = IntArray(w * h) { i ->
            val p = px[i]
            ((p shr 16 and 255) * 299 + (p shr 8 and 255) * 587 + (p and 255) * 114) / 1000
        }
        var sum = 0.0
        var squares = 0.0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val v = (4 * luma[i] - luma[i - 1] - luma[i + 1] - luma[i - w] - luma[i + w]).toDouble()
            sum += v
            squares += v * v
        }
        val n = (w - 2) * (h - 2)
        return squares / n - (sum / n) * (sum / n)
    }

    /** Share of pixels burnt out to white, where detail is lost to glare or overexposure. */
    fun burntOut(px: IntArray): Double =
        px.count { (it shr 16 and 255) >= 252 && (it shr 8 and 255) >= 252 && (it and 255) >= 252 }.toDouble() / px.size.coerceAtLeast(1)
}
