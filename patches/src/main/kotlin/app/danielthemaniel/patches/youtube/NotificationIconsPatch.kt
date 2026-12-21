package app.danielthemaniel.patches.youtube

import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourceFile

/**
 * Replaces the previous / next / play / pause icons of the YouTube media notification with the
 * image files in  defit/youtube/notification_icons/  (inside the patches' resources folder:
 * patches/src/main/resources/defit/youtube/notification_icons/).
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

/** Same lookup style the defit / pokegenie patches use for their bundled files. */
private fun readIconFile(name: String): ByteArray? {
    val path = "defit/youtube/notification_icons/$name"
    val owner = NotificationIconFiles::class.java
    return (owner.getResourceAsStream("/$path") ?: owner.classLoader?.getResourceAsStream(path))
        ?.use { it.readBytes() }
}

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
        // Diagnostics: can this bundle load loose files at all, and from which file?
        try {
            val owner = NotificationIconFiles::class.java
            val control = owner.getResourceAsStream("/defit/login_tutorial/tutorial.css") != null
            println("Notification icons: other patches' bundled files readable = $control")
            println("Notification icons: bundle = ${owner.protectionDomain?.codeSource?.location}")
            println("Notification icons: folder visible = ${owner.getResource("/defit/youtube/notification_icons/") != null}")
        } catch (e: Exception) {
            println("Notification icons: diagnostics failed: ${e.message}")
        }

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
