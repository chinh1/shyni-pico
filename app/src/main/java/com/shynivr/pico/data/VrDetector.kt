package com.shynivr.pico.data

/**
 * Heuristic VR projection & stereo packing detector from video title / filename tags.
 * Matches common conventions: 180, 360, SBS, HSBS, LR, OU, TB, HOU, etc.
 */
object VrDetector {
    private val rx360 = Regex("""(^|[\s._\-\[\(])(360|vr360|equirectangular|equirect)([\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE)
    private val rxFish = Regex("""(^|[\s._\-\[\(])(fisheye|fish[-_ ]?eye|fisheye180|vr180[-_ ]?fish)([\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE)
    private val rx180 = Regex("""(^|[\s._\-\[\(])(180|vr180|180x180)([\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE)
    private val rxSbs = Regex("""(^|[\s._\-\[\(])(sbs|hsbs|fsbs|full[-_ ]?sbs|half[-_ ]?sbs|3d[-_]?sbs|side[-_ ]?by[-_ ]?side|lr|l-r|sbs180|180[-_]?sbs|360[-_]?sbs)([\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE)
    private val rxOu = Regex("""(^|[\s._\-\[\(])(ou|hou|fou|full[-_ ]?ou|half[-_ ]?ou|tb|htb|ftb|full[-_ ]?tb|half[-_ ]?tb|over[-_ ]?under|top[-_ ]?bottom|3d[-_]?tb|3d[-_]?ou|180[-_]?tb|180[-_]?ou|360[-_]?tb|360[-_]?ou)([\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE)

    fun detect(title: String?, filename: String?): Pair<VrProjection, VrStereoMode> {
        val text = "${title.orEmpty()} ${filename.orEmpty()}"
        val projection = when {
            rxFish.containsMatchIn(text) -> VrProjection.FISHEYE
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
