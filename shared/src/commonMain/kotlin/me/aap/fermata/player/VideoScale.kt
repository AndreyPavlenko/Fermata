package me.aap.fermata.player

/** Video scaling modes; [id] matches native `fermata::VideoScale` in `VideoScale.h`. */
enum class VideoScale(val id: Int) {
	BestFit(0),
	Fill(1),
	Stretch(2),
	Original(3),
	Ratio4x3(4),
	Ratio16x9(5);

	/** Visible video area inside a [winW] x [winH] viewport for [vidW] x [vidH] video, clamped to the viewport. */
	fun visibleSize(winW: Float, winH: Float, vidW: Int, vidH: Int): Pair<Float, Float> {
		if (winW <= 0f || winH <= 0f) return 0f to 0f
		val known = vidW > 0 && vidH > 0
		fun fit(aspect: Float) = minOf(winW, winH * aspect) to minOf(winH, winW / aspect)
		return when (this) {
			Fill, Stretch -> winW to winH
			Original -> if (known) minOf(winW, vidW.toFloat()) to minOf(winH, vidH.toFloat()) else winW to winH
			BestFit -> if (known) fit(vidW.toFloat() / vidH) else winW to winH
			Ratio4x3 -> fit(4f / 3f)
			Ratio16x9 -> fit(16f / 9f)
		}
	}
}
