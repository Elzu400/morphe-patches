package app.morphe.patches.music.interaction.sonora

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.patch
import app.morphe.patches.music.interaction.jam.jamQueueSharingPatch
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.music.shared.MusicActivityOnCreateFingerprint
import app.morphe.patches.shared.misc.settings.preference.NonInteractivePreference
import app.morphe.patches.shared.misc.settings.preference.PreferenceCategory
import app.morphe.patches.shared.misc.settings.preference.PreferenceScreenPreference.Sorting
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.shared.misc.settings.preference.TextPreference
import app.morphe.patcher.util.matchAllMethodIndicesForEach
import app.morphe.patcher.util.registersUsed
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction

private const val EXTENSION_CLASS = "Lapp/morphe/extension/music/patches/jam/SonoraButton;"
private const val AUDIO_CLASS = "Lapp/morphe/extension/music/patches/jam/SonoraAudio;"
private const val AUDIO_TRACK = "Landroid/media/AudioTrack;"
private const val SEEK_BAR_PREFERENCE = "app.morphe.extension.shared.settings.preference.SeekBarPreference"

private fun seekBar(key: String) = NonInteractivePreference(
    key,
    tag = SEEK_BAR_PREFERENCE,
    selectable = true
)

@Suppress("unused")
val sonoraSessionsPatch = patch(
    name = "Sonora sessions",
    description = "Adds a button to the player for listening along in a Sonora session. "
            + "Needs Jam to be turned on in the player settings."
) {
    dependsOn(sharedExtensionPatch, settingsPatch, jamQueueSharingPatch)
    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        PreferenceScreen.SONORA.addPreferences(
            PreferenceCategory(
                key = "morphe_music_sonora_button_category",
                preferences = setOf(
                    SwitchPreference("morphe_music_sonora_button", summary = true),
                    SwitchPreference("morphe_music_sonora_hide_jam_bar", summary = true),
                ),
                sorting = Sorting.UNSORTED
            ),
            PreferenceCategory(
                key = "morphe_music_sonora_session_category",
                preferences = setOf(
                    TextPreference("morphe_music_sonora_name"),
                    SwitchPreference("morphe_music_sonora_remember_code", summary = true),
                    SwitchPreference("morphe_music_sonora_member_messages", summary = true),
                ),
                sorting = Sorting.UNSORTED
            ),
            PreferenceCategory(
                key = "morphe_music_sonora_sync_category",
                preferences = setOf(
                    SwitchPreference("morphe_music_sonora_remote_mode", summary = true),
                    SwitchPreference("morphe_music_sonora_tight_sync", summary = true),
                    seekBar("morphe_music_sonora_sync_offset"),
                ),
                sorting = Sorting.UNSORTED
            ),
            PreferenceCategory(
                key = "morphe_music_sonora_pc_category",
                preferences = setOf(
                    SwitchPreference("morphe_music_sonora_pc_volume", summary = true),
                    TextPreference("morphe_music_sonora_pc_key"),
                    TextPreference("morphe_music_sonora_pc_address"),
                    seekBar("morphe_music_sonora_pc_volume_step"),
                ),
                sorting = Sorting.UNSORTED
            )
        )

        MusicActivityOnCreateFingerprint.method.addInstructions(
            0,
            "invoke-static { p0 }, $EXTENSION_CLASS->install(Landroid/app/Activity;)V",
        )
    }

    // After the other patches, which look for these calls or add their own.
    finalize {
        // Every call goes to a static method of the extension that takes the same registers.
        fun redirectAudioTrackCalls(name: String, extensionMethod: String) = Fingerprint(
            filters = listOf(methodCall(definingClass = AUDIO_TRACK, name = name)),
            custom = { _, classDef -> classDef.type != AUDIO_CLASS }
        ).matchAllMethodIndicesForEach { index ->
            val instruction = getInstruction(index)
            val registers = instruction.registersUsed
            val call = "$AUDIO_CLASS->$extensionMethod"
            replaceInstruction(
                index,
                if (instruction is RegisterRangeInstruction) {
                    "invoke-static/range { v${registers.first()} .. v${registers.last()} }, $call"
                } else {
                    "invoke-static { ${registers.joinToString { "v$it" }} }, $call"
                }
            )
        }

        redirectAudioTrackCalls("setVolume", "setVolume(${AUDIO_TRACK}F)I")
        redirectAudioTrackCalls("play", "play($AUDIO_TRACK)V")
    }
}
