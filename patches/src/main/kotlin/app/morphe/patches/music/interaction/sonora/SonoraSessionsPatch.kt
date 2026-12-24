package app.morphe.patches.music.interaction.sonora

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.morphe.patches.music.interaction.jam.jamQueueSharingPatch
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.music.shared.MusicActivityOnCreateFingerprint

private const val EXTENSION_CLASS = "Lapp/morphe/extension/music/patches/jam/SonoraButton;"

@Suppress("unused")
val sonoraSessionsPatch = patch(
    name = "Sonora sessions",
    description = "Adds a button to the player for listening along in a Sonora session. "
            + "Needs Jam to be turned on in the player settings."
) {
    dependsOn(sharedExtensionPatch, jamQueueSharingPatch)
    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        MusicActivityOnCreateFingerprint.method.addInstructions(
            0,
            "invoke-static { p0 }, $EXTENSION_CLASS->install(Landroid/app/Activity;)V",
        )
    }
}
