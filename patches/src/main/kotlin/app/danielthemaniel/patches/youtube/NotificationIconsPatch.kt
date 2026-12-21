package app.danielthemaniel.patches.youtube

import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourceFile

/**
 * Replaces the previous / next / play / pause icons of the YouTube media notification with the
 * image files in  youtube/notification_icons/  (inside the patches' resources folder, next to
 * the existing defit/ and pokegenie/ folders).
 *
 * Same method YouTube uses: image files in res/drawable-<density>/. File names:
 *   <density>__<drawable name>.png     e.g. xxhdpi__quantum_ic_skip_next_white_36.png
 *   <drawable name>.xml                dimmed icons (shown when there is no previous / next video)
 * To use other pictures, just replace the files with ones of the same name and size.
 *
 * Drawable names were checked against YouTube 21.35.448. If a name does not exist in another
 * version, that icon is skipped and the stock one stays.
 */
private object NotificationIconFiles

private fun readIconFile(name: String): ByteArray? =
    NotificationIconFiles::class.java.classLoader
        ?.getResourceAsStream("youtube/notification_icons/$name")
        ?.use { it.readBytes() }

private val ICON_DENSITIES = listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")

private val ICON_NAMES = listOf(
    "quantum_ic_skip_previous_white_36",
    "quantum_ic_skip_next_white_36",
    "quantum_ic_play_arrow_white_36",
    "quantum_ic_pause_white_36",
)

private val ICON_NAMES_DIMMED = listOf(
    "ic_notifications_menu_previous_video_disabled",
    "ic_notifications_menu_next_video_disabled",
    "ic_notification_play_arrow_disabled",
    "ic_notifications_pause_disabled",
)

@Suppress("unused")
val notificationMediaIconsPatch = bytecodePatch(
    name = "Notification media icons",
    description = "Replaces the previous / next / play / pause icons of the media notification."
) {
    compatibleWith(COMPATIBILITY_YOUTUBE)

    execute {
        for (name in ICON_NAMES) {
            for (density in ICON_DENSITIES) {
                val file = "${density}__$name.png"
                val bytes = readIconFile(file)
                if (bytes == null) {
                    println("Notification icon file not found in patches: $file")
                    continue
                }
                try {
                    resourceFile("res/drawable-$density/$name.png").writeBytes(bytes)
                } catch (e: Exception) {
                    println("Notification icon skipped: $name ($density): ${e.message}")
                }
            }
        }

        for (name in ICON_NAMES_DIMMED) {
            val bytes = readIconFile("$name.xml")
            if (bytes == null) {
                println("Notification icon file not found in patches: $name.xml")
                continue
            }
            try {
                resourceFile("res/drawable/$name.xml").writeBytes(bytes)
            } catch (e: Exception) {
                println("Notification icon skipped: $name: ${e.message}")
            }
        }
    }
}
