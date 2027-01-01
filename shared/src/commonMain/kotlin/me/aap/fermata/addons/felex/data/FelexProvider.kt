package me.aap.fermata.addons.felex.data

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.felex_dict_info
import fermata.shared.generated.resources.felex_mode_direct
import fermata.shared.generated.resources.felex_mode_listening
import fermata.shared.generated.resources.felex_mode_mixed
import fermata.shared.generated.resources.felex_mode_reverse
import me.aap.fermata.addons.felex.data.dict.Dict
import me.aap.fermata.addons.felex.data.dict.DictMgr
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.media.idSegments
import org.jetbrains.compose.resources.getString

class FelexFolder(val mgr: DictMgr, override val parent: Browsable) : Browsable {
	override val name get() = mgr.name

	override suspend fun children() = list(mgr, this)
}

class FelexDict(val dict: Dict, override val parent: Browsable) : Browsable {
	override val name get() = dict.name
	override val listIcon get() = Icons.AutoMirrored.Rounded.MenuBook

	override suspend fun children() = TutorMode.entries.map { FelexTutor(it, this) }
}

class FelexTutor(val mode: TutorMode, override val parent: FelexDict) : Playable {
	override val name get() = mode.name
	override val listIcon get() = Icons.AutoMirrored.Rounded.MenuBook

	override suspend fun url() = id

	/** The active session, or a new one. */
	override val player get() = FelexProvider.session(this)
}

/** `felex://<folder>/.../<dict>/<mode>`; dictionaries are `.fxd` files of [DictMgr.root]. */
object FelexProvider : MediaProvider {
	override val scheme = "felex"
	override val name = "Felex"
	override val persistent = false
	private var session: FelexPlayer? = null
	private var cover: ByteArray? = null

	override suspend fun children() = list(DictMgr.root(), this)

	override suspend fun get(id: String): Media? = idSegments(id).fold<String, Media?>(this) { m, seg ->
		(m as? Browsable)?.children()?.firstOrNull { it.name == seg }
	}

	override suspend fun meta(m: Media): MediaMeta? = when (m) {
		is FelexDict -> {
			val d = m.dict
			MediaMeta(
				d.info.name,
				null,
				null,
				0L,
				cover(),
				false,
				getString(Res.string.felex_dict_info, d.wordsCount, d.dirProgress, d.revProgress)
			)
		}

		is FelexTutor -> {
			MediaMeta(
				getString(m.mode.title),
				m.parent.dict.info
					.toString(),
				null,
				0L,
				cover(),
				false
			)
		}

		else -> {
			null
		}
	}

	/** Drops the loaded dictionaries, e.g. after the folders change. */
	suspend fun reset() {
		DictMgr.reset()
		MediaLib.changed()
	}

	suspend fun delete(d: FelexDict) {
		d.dict.deleteFiles()
		MediaLib.remove(d.id)
		MediaLib.changed()
	}

	/** Feeds [text] to the running tutor as if recognized; false if no tutor is waiting for an answer. */
	fun answer(text: String) = session?.answer(text) == true

	internal fun session(t: FelexTutor): FelexPlayer = session?.takeIf { it.state.value.uri == t.id }
		?: FelexPlayer(t.parent.dict, t.mode, t.id) { if (session === it) session = null }.also { session = it }

	private suspend fun cover() = cover ?: Res.readBytes("files/felex/dictionary.png").also { cover = it }
}

val TutorMode.title
	get() =
		when (this) {
			TutorMode.Direct -> Res.string.felex_mode_direct
			TutorMode.Reverse -> Res.string.felex_mode_reverse
			TutorMode.Mixed -> Res.string.felex_mode_mixed
			TutorMode.Listening -> Res.string.felex_mode_listening
		}

private suspend fun list(mgr: DictMgr, parent: Browsable): List<Media> = mgr.content().let { (dirs, dicts) ->
	dirs.map { FelexFolder(it, parent) } +
		dicts.map { FelexDict(it, parent) }
}
