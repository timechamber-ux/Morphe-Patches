package app.danielthemaniel.patches.youtube

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction

private const val EXTENSION_CLASS =
    "Lapp/danielthemaniel/patches/youtube/extension/ThumbnailMediaArtwork;"

/**
 * Matches the call to the public Android API MediaSession.setMetadata(MediaMetadata).
 * Using a framework API instead of obfuscated YouTube names keeps this stable across
 * YouTube updates. (In practice this is the single call inside androidx MediaSessionCompat.)
 * Our own extension code also calls setMetadata, so it is excluded.
 */
object MediaSessionSetMetadataThumbFingerprint : Fingerprint(
    filters = listOf(
        methodCall(
            definingClass = "Landroid/media/session/MediaSession;",
            name = "setMetadata",
            parameters = listOf("Landroid/media/MediaMetadata;")
        )
    ),
    custom = { _, classDef ->
        !classDef.type.startsWith("Lapp/danielthemaniel/") &&
            !classDef.type.startsWith("Lapp/morphe/extension/")
    }
)

@Suppress("unused")
val thumbnailMediaArtworkPatch = bytecodePatch(
    name = "Thumbnail Media Artwork",
    description = "Shows the video's thumbnail as the media notification artwork, " +
        "loaded as soon as the video starts."
) {
    compatibleWith(COMPATIBILITY_YOUTUBE)

    // Same line the Current Frame patch uses. Do NOT enable both patches together.
    extendWith("extensions/youtube.dex")

    execute {
        val fingerprint = MediaSessionSetMetadataThumbFingerprint
        val index = fingerprint.instructionMatches.first().index

        fingerprint.method.apply {
            // invoke-virtual { session, metadata }, MediaSession->setMetadata(MediaMetadata)V
            val call = getInstruction<FiveRegisterInstruction>(index)
            val session = call.registerC
            val metadata = call.registerD

            // Replace the metadata argument with the one carrying the thumbnail.
            addInstructions(
                index,
                """
                    invoke-static { v$session, v$metadata }, $EXTENSION_CLASS->onMetadata(Landroid/media/session/MediaSession;Landroid/media/MediaMetadata;)Landroid/media/MediaMetadata;
                    move-result-object v$metadata
                """
            )
        }
    }
}
