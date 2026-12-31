package com.shynivr.pico.data

/**
 * Heuristic VR projection & stereo packing detector from video title / filename tags.
 * Matches common conventions: 180, 360, SBS, HSBS, LR, OU, TB, HOU, etc.
 */
object VrDetector {
    private val rx360 = Regex("""(^|[\s._\-\[\(])(360|vr360|equirectangular)([\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE)
    private val rx180 = Regex("""(^|[\s._\-\[\(])(180|vr180|180x180|fisheye180)([\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE)
    private val rxSbs = Regex("""(^|[\s._\-\[\(])(sbs|hsbs|half[-_]?sbs|3d[-_]?sbs|lr|l-r|sbs180|180[-_]?sbs|360[-_]?sbs)([\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE)
    private val rxOu = Regex("""(^|[\s._\-\[\(])(ou|hou|tb|htb|over[-_]?under|top[-_]?bottom|3d[-_]?tb|3d[-_]?ou|180[-_]?tb|360[-_]?tb)([\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE)

    fun detect(title: String?, filename: String?): Pair<VrProjection, VrStereoMode> {
        val text = "${title.orEmpty()} ${filename.orEmpty()}"
        val projection = when {
            rx180.containsMatchIn(text) -> VrProjection.VR180
            rx360.containsMatchIn(text) -> VrProjection.VR360
            else -> VrProjection.CURVED
        }
        val stereo = when {
            rxSbs.containsMatchIn(text) -> VrStereoMode.SBS
            rxOu.containsMatchIn(text) -> VrStereoMode.OU
            else -> VrStereoMode.MONO
        }
        return projection to stereo
    }
}
