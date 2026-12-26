package com.btplayer.app.engine.player

import android.net.Uri
import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.data.settings.BtSubtitlePreference
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.bt.TorrentReadRef
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class BtSubtitlesTest {
    private val video = BtSubtitleTarget(TorrentFileRef("sample", 0), srtOnly = false)

    private fun candidates(
        vararg paths: String,
        preference: BtSubtitlePreference = BtSubtitlePreference.SIMPLIFIED,
        remembered: SavedSubtitle.Bt? = null,
    ) =
        btSubtitleCandidates(video, (listOf("Season/Show.01.mkv") + paths).mapIndexed { index, name ->
            TorrentFileLayout(index, name, when {
                ".empty." in name -> 0L
                ".huge." in name -> 4_194_305L
                else -> 128L
            }, isPadding = ".padding." in name)
        }, preference, remembered)

    fun rememberedTrackSurvivesLanguageChangeWithinWatchLimit() {
        val paths = ((1..12).map { "Season/Show.01.zh-CN.$it.srt" } + listOf(
            "Season/Show.01.zh-TW.srt", "Season/Show.02.srt", "Season/Show.01.huge.srt",
            "Season/Show.01.padding.srt", "Season/Show.01.sup", "Season/Show.01.empty.srt",
        )).toTypedArray()
        val saved = SavedSubtitle.Bt(13, SubtitleEncoding.BIG5)
        val initial = candidates(*paths, preference = BtSubtitlePreference.TRADITIONAL)
        check(initial.first().rememberedBy(saved))
        val automatic = candidates(*paths)
        assertEquals((1..12).toList(), automatic.map { it.file.fileIndex })
        val restored = candidates(*paths, remembered = saved)
        assertEquals((1..11).toList() + 13, restored.map { it.file.fileIndex })
        assertEquals(automatic.take(11), restored.take(11))
        check(restored.last().shouldSelect(SubtitleChoice(null, autoRank = 0), saved))
        check(!restored.last().shouldSelect(SubtitleChoice(null), saved))
        for (index in listOf(-1, 0, 1, 12, 14, 15, 16, 17, 18, 999)) {
            assertEquals(automatic, candidates(*paths, remembered = saved.copy(index = index)))
        }
    }

    fun matchesOnlyBoundedSupportedSiblings() {
        val matches = candidates(
            "Season/Show.01.srt", "Season/Show.01.zh-CN.ASS", "Season/Show.01.cht.SSA", "Season/Show.01.en.VTT",
            "Season/Show.01.jpg", "Season/Show.01.sup", "Season/Show.01.padding.srt", "Season/Show.01.empty.ass",
            "Season/Show.01.huge.srt", "Season/Show.010.srt", "Season/Show.02.ass", "Season/Subs/Show.01.srt",
            "Other/Show.01.srt", "Season/Show.01.zip",
        )
        assertEquals(listOf(2, 3, 1, 4), matches.map { it.file.fileIndex })
        val many = (1..30).map { "Season/Show.01.$it.srt" } + "Season/Show.01.chs.srt"
        val limited = candidates(*many.toTypedArray())
        assertEquals(12, limited.size)
        assertEquals(31, limited.first().file.fileIndex)
    }

    fun mixedCaseSubtitleNamesKeepLanguageOrderAndExactDirectory() {
        val matches = candidates(
            "Season/show.01.en.srt", "Season/SHOW.01.chs.ASS", "Season/sHow.01.cht.ssa",
            "Season/shOW.01.vtt", "season/Show.01.srt", "Season/SHOW.010.zh.srt",
            "Season/Show.01.zh-CN.srt", "Season/show.01.zh-cn.mp4",
        )
        assertEquals(listOf(2, 3, 4, 1), matches.map { it.file.fileIndex })
    }

    fun platformFiltersUnsupportedFilesBeforeRankingAndCapping() {
        val unsupported = (1..12).map { "Show.chs.$it." + listOf("ass", "SSA", "vtt")[it % 3] }
        val paths = listOf("Show.mp4") + unsupported + listOf("Show.en.srt", "Show.cht.srt", "Show.chs.SRT")
        val files = paths.mapIndexed { index, path -> TorrentFileLayout(index, path, 128L, isPadding = false) }
        val platform = BtSubtitleTarget(video.file, srtOnly = true)
        fun order(target: BtSubtitleTarget, preference: BtSubtitlePreference) =
            btSubtitleCandidates(target, files, preference).map { it.file.fileIndex }
        assertEquals((1..12).toList(), order(video, BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(15, 14, 13), order(platform, BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(14, 15, 13), order(platform, BtSubtitlePreference.TRADITIONAL))
        assertEquals(listOf(13, 15, 14), order(platform, BtSubtitlePreference.ENGLISH))
    }

    fun languageOrderUsesOnlyTheSuffixAndHonorsPreferences() {
        val names = arrayOf("ENG", "zh-TW", "zh_Hans", "繁中", "简体", "zh", "CHS&ENG")
            .map { "Season/Show.01.$it.ass" }.toTypedArray()
        fun order(pref: BtSubtitlePreference) = candidates(*names, preference = pref).map { it.file.fileIndex }
        assertEquals(listOf(3, 5, 7, 2, 4, 6, 1), order(BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(2, 4), order(BtSubtitlePreference.TRADITIONAL).take(2))
        assertEquals(listOf(1, 7), order(BtSubtitlePreference.ENGLISH).take(2))
    }

    fun joinedBilingualCodesRankBothLanguagesBeforeTheLimit() {
        val names = ((1..12).map { "zh.release$it" } + listOf(
            "CHSENG", "[EngCht]", "ＣＨＴＥＮＧ", "engchs", "chsJpn", "JPNCHT",
        )).map { "Season/Show.01.$it.srt" }.toTypedArray()
        fun order(pref: BtSubtitlePreference) = candidates(*names, preference = pref).map { it.file.fileIndex }
        assertEquals(listOf(13, 16, 17, 14, 15, 18) + (1..6), order(BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(14, 15, 18, 13, 16, 17) + (1..6), order(BtSubtitlePreference.TRADITIONAL))
        assertEquals(listOf(13, 14, 15, 16, 17, 18) + (1..6), order(BtSubtitlePreference.ENGLISH))
        check(candidates(*names, preference = BtSubtitlePreference.MANUAL).none { it.shouldSelect(null) })
    }

    fun joinedBilingualCodesRequireWholeTokens() {
        val matches = candidates(
            "Season/Show.01.myCHSENG.srt", "Season/Show.01.ENGCHT2.ass", "Season/Show.01.chsengine.vtt",
            "Season/Show.01.srt", "Season/Show.01.[CHTENG][forced].ass", "Season/Show.01.JPNCHS.ssa",
            "Season/Show.01.eng.srt", "Season/Show.01.JPNCHS_ENGCHT.vtt",
            preference = BtSubtitlePreference.ENGLISH,
        )
        assertEquals(listOf(5, 7, 8, 6, 4, 1, 2, 3), matches.map { it.file.fileIndex })
    }

    fun bracketedLanguageTagsRankAheadOfUnlabelledTracks() {
        val names = arrayOf(
            "Season/Show.01.srt", "Season/Show.01.(ENG).srt", "Season/Show.01.【CHT】.ass",
            "Season/Show.01.[CHS].srt", "Season/Show.01.（ｚｈ－Ｈａｎｓ）.ass",
            "Season/Show.01.[forced][zh-Hant].ssa", "Season/Show.01.[CHS+ENG].vtt",
            "Season/Show.01.[scene].srt", "Season/Show.01.[engineering].ass", "Season/Show.01.[CHS2].srt",
        )
        fun order(pref: BtSubtitlePreference) = candidates(*names, preference = pref).map { it.file.fileIndex }
        assertEquals(listOf(4, 5, 7, 3, 6, 1, 2, 8, 9, 10), order(BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(3, 6), order(BtSubtitlePreference.TRADITIONAL).take(2))
        assertEquals(listOf(2, 7), order(BtSubtitlePreference.ENGLISH).take(2))
        check(candidates(*names, preference = BtSubtitlePreference.MANUAL).none { it.shouldSelect(null) })
    }

    fun bilingualLabelsAreRecognizedBeforeTheTrackLimit() {
        val names = ((1..12).map { "Season/Show.01.[other$it].srt" } + listOf(
            "Season/Show.01.[繁英雙語].ass", "Season/Show.01.简英.srt", "Season/Show.01.中英双语.vtt",
        )).toTypedArray()
        fun order(pref: BtSubtitlePreference) = candidates(*names, preference = pref).map { it.file.fileIndex }
        assertEquals(listOf(14, 13, 15) + (1..9), order(BtSubtitlePreference.SIMPLIFIED))
        assertEquals(13, order(BtSubtitlePreference.TRADITIONAL).first())
        assertEquals(listOf(13, 14, 15), order(BtSubtitlePreference.ENGLISH).take(3))
    }

    fun bilingualTagsInEitherOrderSurviveTheTrackLimit() {
        val names = ((1..12).map { "other$it" } + listOf(
            "[简日双语]", "【日繁雙字】", "（英中双语）", "中日双字", "日簡", "繁日", "英繁雙語", "日英",
        )).map { "Season/Show.01.$it.srt" }.toTypedArray()
        fun order(pref: BtSubtitlePreference) = candidates(*names, preference = pref).map { it.file.fileIndex }
        assertEquals(listOf(13, 17, 14, 18, 19, 15, 16, 20) + (1..4), order(BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(14, 18, 19), order(BtSubtitlePreference.TRADITIONAL).take(3))
        assertEquals(listOf(15, 19, 20), order(BtSubtitlePreference.ENGLISH).take(3))
        check(candidates(*names, preference = BtSubtitlePreference.MANUAL).none { it.shouldSelect(null) })
    }

    fun bilingualTagsRequireWholeTokens() {
        val names = listOf("日中行程", "簡日記", "英中词典", "双语", "日常", "en", "zh")
            .map { "Season/Show.01.$it.srt" }.toTypedArray()
        val order = candidates(*names, preference = BtSubtitlePreference.ENGLISH).map { it.file.fileIndex }
        assertEquals(listOf(6, 7, 1, 2, 3, 4, 5), order)
    }

    fun shortChineseTagsAreRankedBeforeTheLimitButNotInsideWords() {
        val names = (listOf("简介", "繁星", "英雄") + (1..9).map { "other$it" } +
            listOf("[简]", "【繁】", "（英）", "簡", "简英双字", "繁英雙字", "中英双字"))
            .map { "Season/Show.01.$it.srt" }.toTypedArray()
        fun order(pref: BtSubtitlePreference) = candidates(*names, preference = pref).map { it.file.fileIndex }
        assertEquals(listOf(13, 16, 17, 14, 18, 19, 15) + (1..5), order(BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(14, 18), order(BtSubtitlePreference.TRADITIONAL).take(2))
        assertEquals(listOf(15, 17, 18, 19), order(BtSubtitlePreference.ENGLISH).take(4))
        check(candidates(*names, preference = BtSubtitlePreference.MANUAL).none { it.shouldSelect(null) })
    }

    fun chineseRegionAndScriptTagsRespectThePreferredVariant() {
        val names = arrayOf("zh", "zh-MO", "ZHO_Hans_TW", "chi-Hant-CN", "chi-SG", "zho-HK", "zh-Movie")
            .map { "Season/Show.01.$it.srt" }.toTypedArray()
        fun order(pref: BtSubtitlePreference) = candidates(*names, preference = pref).map { it.file.fileIndex }
        assertEquals(listOf(3, 5, 2, 4, 6, 1, 7), order(BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(2, 4, 6, 3, 5, 1, 7), order(BtSubtitlePreference.TRADITIONAL))
    }

    fun dottedChineseTagsSurviveTheBtTrackLimit() {
        val names = ((1..12).map { "zh.release$it" } + listOf("zh.CN", "zh.TW", "en"))
            .map { "Season/Show.01.$it.srt" }.toTypedArray()
        fun order(pref: BtSubtitlePreference) = candidates(*names, preference = pref).map { it.file.fileIndex }
        assertEquals(listOf(13, 14) + (1..10), order(BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(14, 13) + (1..10), order(BtSubtitlePreference.TRADITIONAL))
        assertEquals(listOf(15, 13, 14) + (1..9), order(BtSubtitlePreference.ENGLISH))
        check(candidates(*names, preference = BtSubtitlePreference.MANUAL).none { it.shouldSelect(null) })
    }

    fun dottedChineseTagsRequireCompleteScriptOrRegionTokens() {
        val names = listOf(
            "zh", "zh.Hant2", "chi.CNextra", "zho.HKfilm", "notzh.SG", "【ZHO.Hant】",
            "chi.Hans", "ZH．sg", "zh.HK", "chi.MO",
        ).map { "Season/Show.01.$it.ass" }.toTypedArray()
        fun order(pref: BtSubtitlePreference) = candidates(*names, preference = pref).map { it.file.fileIndex }
        assertEquals(listOf(7, 8, 6, 9, 10, 1, 2, 3, 4, 5), order(BtSubtitlePreference.SIMPLIFIED))
        assertEquals(listOf(6, 9, 10, 7, 8, 1, 2, 3, 4, 5), order(BtSubtitlePreference.TRADITIONAL))
    }


    fun latePreferredTrackNeverOverridesAManualChoice() {
        val (sc, tc) = candidates("Season/Show.01.cht.srt", "Season/Show.01.chs.srt")
        check(tc.shouldSelect(null))
        check(sc.shouldSelect(SubtitleChoice(null, autoRank = tc.rank)))
        check(!tc.shouldSelect(SubtitleChoice(null, autoRank = sc.rank)))
        check(!sc.shouldSelect(SubtitleChoice(null)))
        check(!sc.shouldSelect(SubtitleChoice(2)))
        check(!sc.copy(preference = BtSubtitlePreference.MANUAL).shouldSelect(null))
    }

    fun watchesAreIndependentAndStopAfterFirstCompleteRange() = runBlocking {
        val matches = candidates("Season/Show.01.chs.srt", "Season/Show.01.en.srt")
        val ready = listOf(CachedRangeSegment(0f, 1f))
        val release = CompletableDeferred<Unit>()
        val observed = mutableListOf<Int>()
        withTimeout(5_000) {
            completedBtSubtitles(matches) { ref ->
                if (ref.fileIndex == 2) flowOf(ready, ready) else flow {
                    emit(emptyList())
                    emit(listOf(CachedRangeSegment(0f, 0.5f), CachedRangeSegment(0.75f, 1f)))
                    release.await()
                    emit(ready)
                }
            }.collect {
                observed.add(it.file.fileIndex)
                release.complete(Unit)
            }
        }
        assertEquals(listOf(2, 1), observed)
    }

    fun ignoresDisguisedAndEmptyFilesBeforeAttaching() {
        val helper = SubtitleCharsetHelper()
        assertEquals(null, helper.detectFormat(" "))
        assertEquals(null, helper.detectFormat("<html>00:00:00,000 --> 00:00:03,000</html>"))
        assertEquals("srt", helper.detectFormat("1\n00:00:01 --> 00:00:03\n字幕\n"))
        assertEquals("vtt", helper.detectFormat("WEBVTT\n\n00:01.000 --> 00:03.000\nhello"))
        assertEquals("ass", helper.detectFormat("[Events]\nDialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,你好"))
    }

    fun verifiedPartFileKeepsTheOriginalSubtitleNameAndBytes() = runBlocking {
        val cue = "1\n00:00:01,000 --> 00:00:03,000\n中文字幕\n".toByteArray(charset("GB18030"))
        var released = 0
        val ref = TorrentReadRef(TorrentFileRef("sample", 1), cue.size.toLong(), 1, 1, Job(), release = { released++ })
        val source = readPartFileSubtitle("Show.chs.srt", ref, SubtitleCharsetHelper()) { active, offset, count ->
            check(active === ref && active.lifetime.isActive)
            assertEquals(0L, offset)
            assertEquals(cue.size, count)
            cue
        }
        assertEquals("Show.chs.srt", requireNotNull(source).name)
        check(source.bytes.contentEquals(cue))
        assertEquals(1, released)
    }

    fun partFileRejectsInvalidSizesShortReadsAndRevokedReferences() = runBlocking {
        val helper = SubtitleCharsetHelper()
        var released = 0
        fun ref(size: Long) = TorrentReadRef(TorrentFileRef("sample", 1), size, 1, 1, Job(), release = { released++ })
        for (size in listOf(0L, SubtitleCharsetHelper.MAX_FILE + 1L)) {
            assertEquals(null, readPartFileSubtitle("s.srt", ref(size), helper) { _, _, _ -> error("Invalid read") })
        }
        assertEquals(null, readPartFileSubtitle("s.srt", ref(10), helper) { _, _, _ -> ByteArray(9) })
        assertEquals(null, readPartFileSubtitle("s.srt", ref(10), helper) { active, _, _ ->
            active.lifetime.cancel()
            ByteArray(10)
        })
        assertEquals(4, released)
    }

    fun changingEncodingRetainsTheVerifiedFileReference() = runBlocking {
        val dir = Files.createTempDirectory("bt-sidecar").toFile()
        val ref = TorrentFileRef("sample", 1)
        val helper = SubtitleCharsetHelper()
        val session = SubtitleSession()
        val cue = "1\n00:00:00,100 --> 00:00:03,000\n繁體中文\n"
        val source = SubtitleSource("clip.cht.srt", cue.toByteArray(charset("Big5")))
        try {
            val draft = SubtitleDraft(session, Uri.EMPTY, source, null, helper, ref)
            session.install(draft, SubtitleEncoding.AUTO, draft.decode(SubtitleEncoding.AUTO), dir, helper) {}
            val edit = SubtitleDraft(session, Uri.EMPTY, source, session.tracks.single(), helper)
            session.install(edit, SubtitleEncoding.BIG5, edit.decode(SubtitleEncoding.BIG5), dir, helper) {}
            assertEquals(ref, session.tracks.single().btFile)
            assertEquals(cue, dir.listFiles()!!.single().readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
