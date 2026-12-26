package com.btplayer.app.engine

import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.engine.stream.OnlineHlsTest
import com.btplayer.app.engine.stream.committedReadRecoveryRequiresAllConditions
import com.btplayer.app.engine.stream.samePieceSeekRetainsCommittedRead
import com.btplayer.app.engine.stream.committedSeekInsideDeliveredBytesKeepsTheWaitingResponse
import com.btplayer.app.engine.stream.deliveredSeekRangeIsHalfOpenAndResponseRelative
import com.btplayer.app.engine.stream.continuationStopsAtReplacementOrEpochChange
import com.btplayer.app.engine.stream.staleReconnectRequiresSameOffsetWithinWindow
import com.btplayer.app.engine.stream.rejectedReconnectWithoutTargetGetInterruptsOnlyItsSeek
import com.btplayer.app.engine.stream.unrelatedRequestsDoNotSignalAnInterruptedSeek
import com.btplayer.app.engine.stream.reopensAtMostOncePerSeek
import com.btplayer.app.engine.player.PlatformSrtTest
import com.btplayer.app.engine.player.PlaybackRecoveryTest
import com.btplayer.app.engine.player.VideoOutputTraceTest
import com.btplayer.app.engine.player.MpvOptionsTest
import com.btplayer.app.engine.player.SecondarySubtitleTest
import com.btplayer.app.engine.player.AssSubtitleFontsTest
import com.btplayer.app.engine.player.BtSubtitlesTest
import com.btplayer.app.engine.player.SubtitleMemoryTest
import com.btplayer.app.engine.player.SubtitleCharsetTest
import com.btplayer.app.engine.player.SubtitleAppearanceTest

import com.btplayer.app.core.model.ShortMagnetTest
import com.btplayer.app.engine.source.BuiltinRulesTest
import com.btplayer.app.engine.source.SearchRuleExtensionTest
import com.btplayer.app.engine.source.SubtitleSearchTest
import com.btplayer.app.engine.source.SubtitleServiceTest
import com.btplayer.app.engine.source.SubtitleCancellationTest
import com.btplayer.app.engine.source.SubtitleLibraryTest
import com.btplayer.app.engine.source.OnlinePlaybackTest
import com.btplayer.app.ui.AggregateSearchTest
import com.btplayer.app.ui.player.chineseSubtitleAliasesRequireWholeLanguageFields
import com.btplayer.app.ui.player.chineseSubtitleFiltersPreserveUnspecifiedResults
import com.btplayer.app.ui.player.chineseSubtitleNamesShareFiltersWithLanguageCodes
import com.btplayer.app.ui.player.compactChineseSubtitleTagsStayInFilters
import com.btplayer.app.ui.player.subtitleLabelsRespectScriptBeforeRegion
import com.btplayer.app.ui.BrowserLinksTest
import com.btplayer.app.engine.source.RuleSubscriptionTest
import com.btplayer.app.engine.source.SourceMirrorsTest
import com.btplayer.app.engine.source.DiscoverAggregationTest
import com.btplayer.app.engine.source.CodeMagnetTest
import com.btplayer.app.engine.source.WorkProfileTest
import com.btplayer.app.engine.source.SourceCoverTest
import com.btplayer.app.engine.source.apkRuleAssetsMatch
import com.btplayer.app.ui.PreviewPlaybackTest
import com.btplayer.app.ui.SettingsLayoutTest
import com.btplayer.app.ui.home.torrentDefaultSelectionStillSkipsTrailersAndPadding
import com.btplayer.app.ui.home.torrentVideoTypesMatchTheEngineAndKeepCompanions
import com.btplayer.app.ui.SourceReviewTest
import com.btplayer.app.ui.MagnetTextTest
import com.btplayer.app.ui.ParseQueueTest
import com.btplayer.app.core.network.SourceNetworkTest
import com.btplayer.app.engine.source.RuleEngineTest
import com.btplayer.app.engine.source.JavBusMediaTest
import com.btplayer.app.engine.source.ProfileFallbackTest
import com.btplayer.app.engine.source.WorkMetadataTest
import com.btplayer.app.engine.source.RuleImportTest
import com.btplayer.app.engine.source.WorkCodeTest
import com.btplayer.app.core.storage.HashNormalizerTest
import com.btplayer.app.engine.bt.BandwidthAndDiagnosticsTest
import com.btplayer.app.engine.bt.FilePrioritySelectionTest
import com.btplayer.app.engine.bt.PiecePoolTest
import com.btplayer.app.engine.bt.SharedFilePieceTest
import com.btplayer.app.engine.bt.PlaybackBlockRetryTest
import com.btplayer.app.engine.bt.cancelledReadLogsDebugAndTimeoutLogsWarning
import com.btplayer.app.engine.bt.aboutDiagnosticsIncludeEachDownloadWithoutRawIds
import com.btplayer.app.engine.bt.periodicDownloadSamplesAreRateLimitedAndReportIsNumeric
import com.btplayer.app.engine.bt.tailMoovSchedulesHeadAndActualIndexTogether
import com.btplayer.app.engine.bt.PiecePriorityPlanTest
import com.btplayer.app.engine.bt.PlaybackFileRecoveryTest
import com.btplayer.app.engine.bt.HybridMetadataTest
import com.btplayer.app.engine.bt.PlaybackPieceWindowTest
import com.btplayer.app.engine.bt.VerifiedTargetRateTest
import com.btplayer.app.engine.bt.ProbeBudgetTest
import com.btplayer.app.engine.bt.ResumePeersTest
import com.btplayer.app.engine.bt.previewProgressCountsOnlyTargetBlocksAndVerification
import com.btplayer.app.engine.preview.previewSlotSchedulerSkipsBlockedSlot370AndAutoFillsWhenVerified
import com.btplayer.app.engine.preview.previewSlotYieldRetryCapIndependentAndFixedSlotMapping
import com.btplayer.app.engine.preview.previewDecoderFailuresRetryOnlyMissingSlots
import com.btplayer.app.engine.preview.restoredSamplesSkipDownloadsAndDuplicateFrames
import com.btplayer.app.engine.bt.TrackerTiersTest
import com.btplayer.app.engine.bt.TorrentCardStateTest
import com.btplayer.app.engine.preview.PreviewBlockCacheTest
import com.btplayer.app.engine.preview.PreviewFailureTest
import com.btplayer.app.engine.preview.PreviewFrameCacheTest
import com.btplayer.app.engine.preview.splitPreviewSamplingPreservesPreviousOutput
import com.btplayer.app.engine.preview.coverLuminanceHasPicture
import com.btplayer.app.engine.player.containerIndexHandlesTwoEntryElstSampleAAndFallbacks
import com.btplayer.app.engine.player.largeTailMoovUsesBoundedReadsAndExactOffsets
import com.btplayer.app.engine.player.continuousPlayableTruncatesAtAudioGapAndCoversKeyframeOnSeek
import com.btplayer.app.engine.player.verifiedTailNeedsExactCoverageOfRemainingPlayback
import com.btplayer.app.engine.player.offsetAtInvertsTimeInterpolation
import com.btplayer.app.engine.player.playbackInterpolationIsMonotonic
import com.btplayer.app.engine.player.readsContainerKeyframePositions
import com.btplayer.app.engine.player.seekBoundarySkipsFinishedSegmentsButKeepsTheRequiredKeyframe
import com.btplayer.app.engine.player.samplingKeepsBothAxesStrictlyMonotonic
import com.btplayer.app.engine.player.snapSegmentsTrimPieceAndUseKeyframe
import com.btplayer.app.engine.player.thinsDenseKeyframeIndexEvenly
import com.btplayer.app.engine.stream.completedReadsAreNotCutDuringASeekRecheck
import com.btplayer.app.engine.stream.verifiedReadsLeaveTheNetworkWaitWithoutCancellingDelivery
import com.btplayer.app.engine.stream.staleBlockedReadCancelsOnlyWhenWaitingPastGrace
import com.btplayer.app.ui.BookshelfCoversTest
import com.btplayer.app.ui.player.compactTrackLabelsKeepSuffixAndDistinguishCollisions
import com.btplayer.app.ui.player.playerControlsWrapBeforeClippingSpeed
import com.btplayer.app.engine.player.quickVisibilityOnlyChangesTheAttachedSubtitleLayers
import com.btplayer.app.engine.player.quickVisibilityRollsBackIfTheSecondLayerFails
import com.btplayer.app.engine.player.hiddenTrackPollDoesNotReenableThePair
import com.btplayer.app.engine.player.previewUsesThePlatformSubtitleSizeAcrossSliderSteps
import com.btplayer.app.engine.player.quickSubtitleToggleRestoresThePrimaryOrOpensThePicker
import com.btplayer.app.engine.player.quickSubtitleToggleRestoresBothFilesAcrossTrackIdChanges
import com.btplayer.app.engine.player.quickSubtitleToggleNeverAssignsTheSameTrackTwice
import com.btplayer.app.ui.player.subtitleHeadingsKeepRoomForLargeActions
import com.btplayer.app.ui.player.subtitleLabelsDisambiguateLanguageAndMissingMetadata
import com.btplayer.app.ui.player.subtitleLabelsKeepLongSelectionKeysOutOfTheDisplay
import com.btplayer.app.ui.player.quickJumpSnapKeepsDirectionAndStepLimit
import com.btplayer.app.ui.player.downloadHintStaysWithTitleUntilFadeEnds
import com.btplayer.app.ui.player.downloadHintYieldsToGesturesAndRequiresActivePlayback
import com.btplayer.app.ui.player.preciseSubtitleTimingAcceptsOnlyBoundedMilliseconds
import com.btplayer.app.ui.player.platformSyncRequiresASelectedAppTimedTrack
import com.btplayer.app.ui.player.onlineActionsFollowTheCurrentSubtitleBackend
import com.btplayer.app.ui.player.subtitleNudgesPreservePrecisionAndStopAtBothLimits
import com.btplayer.app.ui.player.queuedSubtitleStepsUseThePreviousResult
import java.io.File

/** Standalone JVM suite so engine tests can run without changing the app's Gradle dependencies. */
object EngineJvmChecks {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size == 2 && args[0] == "--apk") {
            apkRuleAssetsMatch(File(args[1])).sorted().forEach { println("PASS APK $it") }
            return
        }
        require(args.isEmpty()) { "Usage: EngineJvmChecks [--apk <apk>]" }
        val tests = listOf(
            ::diagnosticsKeepSanitizedEventsWithoutNativeLogcat,
            AndroidBackupRulesTest()::manifestDisablesBackupAndReferencesBothPolicies,
            AndroidBackupRulesTest()::legacyBackupExcludesAllAppData,
            AndroidBackupRulesTest()::cloudBackupAndDeviceTransferIndependentlyExcludeAllAppData,
            SubtitleLibraryTest()::inventorySeparatesLocalAndBtAndCountsOnlyDownloads,
            SubtitleLibraryTest()::confirmedRemovalRejectsChangedOrForeignFilesAndPreservesOtherVideos,
            SubtitleServiceTest()::downloadedMinuteSrtReplaysFromOriginalBytes,
            SubtitleServiceTest()::onlineSrtWithWholeStartAndFractionalEndKeepsOriginalBytes,
            SubtitleSearchTest()::earlySubtitleResultsKeepProviderOrderAndSnapshotIdentity,
            SubtitleSearchTest()::cancellingSubtitleSearchStopsWaitingSourcesAndKeepsMatches,
            SubtitleSearchTest()::emptySubtitleResultsWaitForEverySourceAndKeepFailures,
            SubtitleSearchTest()::emptySearchMessageDistinguishesUnavailableSourcesFromNoMatches,
            SubtitleServiceTest()::allEnabledSubtitleSourcesKeepTheirOwnResultsAndFailures,
            SubtitleServiceTest()::xunleiDoesNotSendCredentialsOrRetryOnRateLimit,
            SubtitleServiceTest()::subtitleCatFollowsOnlyTwoResultPagesAndExistingFiles,
            SubtitleServiceTest()::unavailableSubtitleSourcesAreNotAnEmptySearch,
            SubtitleServiceTest()::subtitleCatKeepsNetworkAndDetailErrorsWhenNothingWasFound,
            SubtitleServiceTest()::subtitleCatChallengesLeaveOtherResultsUsable,
            SubtitleServiceTest()::subtitleCatDistinguishesRejectedLinksFromEmptyPages,
            SubtitleServiceTest()::subtitleCatKeepsValidResultsAlongsideRejectedDownloadLinks,
            SubtitleServiceTest()::subtitleCatCanDownloadTheSecondResultAfterAStaleLink,
            SubtitleServiceTest()::subtitleCatKeepsTheMissingDetailErrorWhenTheNextPageIsEmpty,
            SubtitleServiceTest()::subtitleCatStopsOnChallengeEvenWhenTheStatusIsNotFound,
            SubtitleServiceTest()::subtitleCatStopsAfterDetailChallengeAndKeepsFirstPage,
            SubtitleServiceTest()::subtitleCatBrowserSelectionIsBoundToTheSite,
            SubtitleServiceTest()::subtitleCatBrowserZipUsesExistingArchiveChecksAndCache,
            SubtitleServiceTest()::subtitleCatValidatesFilesAgainBeforeDownload,
            SubtitleServiceTest()::subtitleEmptyResultsOfferManualAlternatives,
            SubtitleServiceTest()::xunleiMergesVariantsAndRanksChineseByDuration,
            SubtitleServiceTest()::xunleiLanguageMetadataTakesPriorityOverTheTitle,
            SubtitleServiceTest()::xunleiUsesFilenameHintsOnlyWhenLanguageIsMissingOrGeneric,
            SubtitleServiceTest()::xunleiKeepsUsableMatchesWhenOneVariantFails,
            SubtitleServiceTest()::xunleiDistinguishesInvalidRowsFromEmptyResults,
            SubtitleServiceTest()::xunleiRestrictsDownloadsAndRedirects,
            SubtitleServiceTest()::oldSubtitleCredentialIsRemovedWithoutChangingOtherSettings,
            SubtitleCancellationTest()::cancelledSearchClosesCallsAndSkipsFallback,
            SubtitleCancellationTest()::cancelledDownloadClosesStreamAndAllowsCleanRetry,
            SubtitleServiceTest()::xunleiSearchAndOfflineReplayPreserveOriginalEncoding,
            SubtitleServiceTest()::explicitDownloadRepairsDamagedSubtitlesOnlyAfterValidation,
            SubtitleServiceTest()::invalidSizedDownloadsStayRemovableAndAreNeverReused,
            SubtitleServiceTest()::incompleteOnlineZipIsNotSavedEvenWhenTheFirstEpisodePlays,
            SubtitleServiceTest()::interruptedEpisodePackIsRepairedOnlyFromACompleteDownload,
            SubtitleServiceTest()::subtitleRuleDistinguishesBadLinksFromNoMatches,
            SubtitleServiceTest()::subtitleRuleKeepsOnlyUsableFilesAndPreservesQueryParameters,
            SubtitleServiceTest()::onlineZipWithAppleDoubleMetadataPreservesOriginalDownload,
            SubtitleCharsetTest()::appleDoubleEntriesDoNotHideSubtitlesOrGetExtracted,
            SubtitleCharsetTest()::appleDoubleFilteringKeepsRealDotFilesAndArchiveChecks,
            SubtitleServiceTest()::rejectsHtmlUnsupportedArchivesAndUnsafeZipWithoutSaving,
            SubtitleServiceTest()::onlineZipAcceptsLaterCuesAndStillValidatesTheWholeArchive,
            SubtitleServiceTest()::subtitleSearchRespectsManualMirrorUntilCleared,
            SubtitleServiceTest()::subtitleSearchRetriesOnlyNetworkFailuresOnVerifiedMirrors,
            SubtitleServiceTest()::subtitleRulesLimitDownloadsToTheSourceAndRespectDisablement,
            SubtitleServiceTest()::westernDownloadPreservesBytesForOfflineReplay,
            SubtitleServiceTest()::truncatedChineseDownloadIsNotCachedAsWesternText,
            SubtitleCharsetTest()::westernSubtitlesSupportFallbackAndExplicitCorrection,
            SubtitleCharsetTest()::smartApostrophesInEnglishContractionsSurviveAutomaticDecoding,
            SubtitleCharsetTest()::smartApostropheDetectionRequiresWholeWordsAndNoOtherHighBytes,
            SubtitleCharsetTest()::westernFallbackRequiresMoreThanAnAdjacentMultibyteRun,
            SubtitleServiceTest()::emptyQueryAndRateLimitDoNotTriggerAdditionalRequests,
            SubtitleServiceTest()::forgetDuringSubtitleCommitDoesNotRecreateTaskFiles,
            SubtitleServiceTest()::forgetDuringTransferRejectsLateSubtitleWithoutBlockingCleanup,
            SubtitleServiceTest()::subtitleKeywordKeepsMovieNamesAndDropsPrivatePaths,
            SubtitleServiceTest()::subtitleKeywordKeepsMultipartCodesDistinct,
            SubtitleServiceTest()::numberedShowKeepsItsTitleForLocalAndTorrentSubtitleSearch,
            SubtitleServiceTest()::numberedShowDetectionKeepsExplicitAndStandaloneWorkCodes,
            SubtitleServiceTest()::torrentSearchUsesThePlayingEpisodeAndNeverTheTaskId,
            SubtitleServiceTest()::videoExtensionsDoNotLeakIntoEpisodeSearchOrRetry,
            SubtitleServiceTest()::compoundReleaseTagsKeepTheEpisodeForSearchAndRetry,
            SubtitleServiceTest()::bareTorrentEpisodesIgnoreReleaseTagsInFilesAndTitles,
            SubtitleServiceTest()::taggedTorrentEpisodesKeepAmbiguityAndPrivateTitlesOutOfSearch,
            SubtitleServiceTest()::codecSuffixesKeepEpisodeSearchAndRetryConsistent,
            SubtitleServiceTest()::torrentSeasonTitlesKeepTheShowAndThePlayingEpisode,
            SubtitleServiceTest()::torrentSeasonTitlesRejectConflictsAndPrivateNames,
            SubtitleServiceTest()::separatedSeasonAndEpisodeKeepTheShowForSearchAndRetry,
            SubtitleServiceTest()::separatedSeasonAndEpisodeRequireCompleteTokens,
            SubtitleServiceTest()::mixedReleaseTagsKeepTheEpisodeForSearchAndRetry,
            SubtitleServiceTest()::mixedReleaseTagsPreserveTitlesCodesAndAmbiguousEpisodes,
            SubtitleServiceTest()::codecCleaningLeavesTitlesAndExplicitWorkCodesAlone,
            SubtitleServiceTest()::technicalSuffixOnlyCutsOutsideCompleteTags,
            SubtitleServiceTest()::bracketedEpisodesSurviveAutomaticSearchAndRetry,
            SubtitleServiceTest()::retryOffersOneWordTitlesAfterEpisodeBracketsAreRemoved,
            SubtitleServiceTest()::retryNeverShortensExplicitCodesOrDiscLabelsToTheirPrefix,
            SubtitleServiceTest()::xunleiTriesTheOriginalEpisodeBeforeCodeVariants,
            SubtitleServiceTest()::xunleiFallsBackToBothCodeFormsAfterAnEmptyEpisodeSearch,
            SubtitleServiceTest()::xunleiStopsAfterRateLimitingTheOriginalEpisode,
            SubtitleServiceTest()::bracketedTorrentEpisodesUseOnlyTheMatchingShowTitle,
            SubtitleServiceTest()::releaseTagsAndExplicitCodesAreNotEpisodeNumbers,
            SubtitleServiceTest()::torrentSearchCombinesBareEpisodesWithTheCollectionTitle,
            SubtitleServiceTest()::subtitleKeywordKeepsTitlesWithEpisodeAndDiscLabels,
            SubtitleServiceTest()::wholeSecondSrtCuesArePlayableWithoutChangingOtherText,
            BtSubtitlesTest()::matchesOnlyBoundedSupportedSiblings,
            BtSubtitlesTest()::mixedCaseSubtitleNamesKeepLanguageOrderAndExactDirectory,
            SubtitleMemoryTest()::settingsArePerVideoAndResetRestoresDefaults,
            SubtitleMemoryTest()::embeddedSelectionFollowsLanguageAcrossBackendIds,
            SubtitleMemoryTest()::embeddedSelectionDistinguishesRepeatedLanguagesAndIgnoresExternalTracks,
            SubtitleMemoryTest()::untaggedAndLegacyEmbeddedSelectionsStaySeparate,
            SubtitleMemoryTest()::damagedSettingsFallBackWithoutOpeningArbitraryFiles,
            SubtitleMemoryTest()::importedSourcePreservesEncodingAndOnlyTheChosenEntry,
            SubtitleMemoryTest()::restoredDownloadMatchesOnlyItsOwnFileAndRetainsManualEncoding,
            SubtitleMemoryTest()::restoredLocalAndArchiveEntriesNeverClaimDownloadsByTitle,
            SubtitleMemoryTest()::downloadedZipRestoresTheExactMemberAndSurvivesArchiveRemoval,
            SubtitleMemoryTest()::missingZipKeepsItsIdentityUntilItIsDownloadedAgain,
            SubtitleMemoryTest()::archiveMemoryRejectsUnsafeNamesAndUnmanagedSources,
            SubtitleMemoryTest()::cleanupLeavesARecoverableSelectionWhenTheMainFileIsDamaged,
            SubtitleMemoryTest()::cleanupProtectsTheFirstImportAndDoesNotUndoReset,
            SubtitleMemoryTest()::failedBackupDoesNotDiscardSourceFiles,
            SubtitleMemoryTest()::missingDocumentUsesOnlyTheCurrentTracksOriginalBytes,
            SubtitleMemoryTest()::cachedSubtitleDoesNotOverrideLiveFilesOrValidationErrors,
            SubtitleMemoryTest()::rememberedBtIndexBeatsAutomaticLanguageButNotNewUserChoices,
            BtSubtitlesTest()::rememberedTrackSurvivesLanguageChangeWithinWatchLimit,
            BtSubtitlesTest()::languageOrderUsesOnlyTheSuffixAndHonorsPreferences,
            BtSubtitlesTest()::joinedBilingualCodesRankBothLanguagesBeforeTheLimit,
            BtSubtitlesTest()::joinedBilingualCodesRequireWholeTokens,
            BtSubtitlesTest()::bracketedLanguageTagsRankAheadOfUnlabelledTracks,
            BtSubtitlesTest()::bilingualLabelsAreRecognizedBeforeTheTrackLimit,
            BtSubtitlesTest()::bilingualTagsInEitherOrderSurviveTheTrackLimit,
            BtSubtitlesTest()::bilingualTagsRequireWholeTokens,
            BtSubtitlesTest()::shortChineseTagsAreRankedBeforeTheLimitButNotInsideWords,
            BtSubtitlesTest()::chineseRegionAndScriptTagsRespectThePreferredVariant,
            BtSubtitlesTest()::dottedChineseTagsSurviveTheBtTrackLimit,
            BtSubtitlesTest()::dottedChineseTagsRequireCompleteScriptOrRegionTokens,
            BtSubtitlesTest()::latePreferredTrackNeverOverridesAManualChoice,
            BtSubtitlesTest()::watchesAreIndependentAndStopAfterFirstCompleteRange,
            BtSubtitlesTest()::platformFiltersUnsupportedFilesBeforeRankingAndCapping,
            BtSubtitlesTest()::ignoresDisguisedAndEmptyFilesBeforeAttaching,
            BtSubtitlesTest()::verifiedPartFileKeepsTheOriginalSubtitleNameAndBytes,
            BtSubtitlesTest()::partFileRejectsInvalidSizesShortReadsAndRevokedReferences,
            BtSubtitlesTest()::changingEncodingRetainsTheVerifiedFileReference,
            AssSubtitleFontsTest()::bundledFontCoversChineseAndMatchesMpvFamily,
            SubtitleAppearanceTest()::storedStyleDefaultsAndValuesRoundTrip,
            SubtitleAppearanceTest()::managementSummaryReflectsStoredStyleAndConfiguredSources,
            SubtitleAppearanceTest()::scalePercentRoundsLegacyValuesAndPreservesEverySliderStep,
            SubtitleAppearanceTest()::mpvCaptionsStayRelativeToVideoAcrossRotationAndControls,
            SubtitleAppearanceTest()::letterboxingOnlyMovesCaptionsForControlsInsideThePicture,
            SubtitleAppearanceTest()::croppedOrUnknownPictureKeepsTheSurfaceLimits,
            SubtitleAppearanceTest()::mpvStylesAreReversibleWithoutOverridingAss,
            SubtitleAppearanceTest()::controlsOnlyLiftSubtitlesWhenTheyOverlap,
            SubtitleAppearanceTest()::landscapeControlsLeaveBothMpvTracksAndPlatformCaptionsInPlace,
            SubtitleAppearanceTest()::landscapeLongCaptionsKeepTheirLockInsetWhenControlsFade,
            SubtitleAppearanceTest()::returningToPortraitRestoresControlAvoidanceInsideThePicture,
            SubtitleAppearanceTest()::platformTextFitsBetweenTheTitleAndPlaybackControls,
            SubtitleAppearanceTest()::platformCaptionsFollowThePictureThroughRotation,
            SubtitleAppearanceTest()::onlyCaptionsCrossingTheLockNeedAnInset,
            AssSubtitleFontsTest()::missingSystemFontReusesAndRepairsThePrivateCopy,
            AssSubtitleFontsTest()::failedLinkFallsBackAndCopyFailuresKeepPlaybackAvailable,
            SubtitleCharsetTest()::unsupportedArchivesAreIdentifiedBeforeSubtitlePreview,
            SubtitleCharsetTest()::renamedZipUsesArchiveSelectionAndValidation,
            SubtitleCharsetTest()::archiveProbePreservesShortReadsAndOtherFailures,
            SubtitleCharsetTest()::ambiguousGbkIsNotMistakenForMixedScriptUtf8,
            SubtitleCharsetTest()::unnumberedSrtGetsIndicesOnlyInThePlaybackCopy,
            SubtitleCharsetTest()::srtNumberingHandlesWholeSecondsAndKeepsExistingIndices,
            SubtitleCharsetTest()::srtPreambleDoesNotHideTheFirstCueOrModifyTheOriginal,
            SubtitleCharsetTest()::srtPreambleKeepsUntimedFilesOtherFormatsAndEarlierCues,
            SubtitleCharsetTest()::unnumberedSrtHandlesMixedTimestampPrecision,
            SubtitleCharsetTest()::shortSrtTimestampsGainHoursBeforeNumbering,
            SubtitleCharsetTest()::mixedHourSrtKeepsIndicesAndClockText,
            SubtitleCharsetTest()::srtTimingWhitespaceLoadsAndSeeksWithoutLeakingMetadata,
            SubtitleCharsetTest()::srtWhitespaceRepairPreservesDialogueAndRejectsSplitRanges,
            SubtitleCharsetTest()::srtFractionsKeepMillisecondBoundariesAcrossImportAndSeek,
            SubtitleCharsetTest()::srtAllowsUnpaddedFieldsWithoutAcceptingBrokenClocks,
            SubtitleCharsetTest()::dottedSrtIndicesStayOutOfDialogue,
            SubtitleCharsetTest()::bilingualSrtRowsSurvivePlaybackCopyPreviewAndSeek,
            SubtitleCharsetTest()::srtPaddingDoesNotHideTheOnlyLineOrAttachUntimedNotes,
            SubtitleCharsetTest()::packedDottedIndicesUseTheSameBoundariesInBothPlayersAndPreview,
            SubtitleCharsetTest()::paddedBreaksBeforeSrtHeadersKeepNumbersAndRemoveInvisibleRows,
            SubtitleCharsetTest()::paddedBreaksPreserveDialogueSpacingAndHandleLongRuns,
            SubtitleCharsetTest()::numericDialogueBeforeMissingIndicesIsNotConsumedByThePlayer,
            SubtitleCharsetTest()::numberedSrtPadsShortFractionsWithoutRewritingDialogue,
            SubtitleCharsetTest()::traditionalChineseAndManualOverrideUseOriginalBytes,
            SubtitleCharsetTest()::detectsOnlyCompleteIncreasingRangesWithDialogue,
            SubtitleCharsetTest()::webVttNotesAndStyleBlocksCannotSupplyCues,
            SubtitleCharsetTest()::webVttRepairsHeaderAndTimestampsOnlyInPlaybackCopy,
            SubtitleCharsetTest()::webVttSeparatesPaddedBlocksAndKeepsCueIds,
            SubtitleCharsetTest()::webVttRepairsIdeographicSpacingOnlyAtCueBoundaries,
            SubtitleCharsetTest()::webVttRepairsMissingSeparatorsAndKeepsNumericCueIds,
            SubtitleCharsetTest()::webVttKeepsNumericDialogueAndIgnoresRangesInsideMetadata,
            SubtitleCharsetTest()::webVttIgnoresInvisiblePaddingAroundTimingAndBlockBoundaries,
            SubtitleCharsetTest()::webVttPreservesInvisibleCharactersInTextButRequiresRealDialogue,
            SubtitleCharsetTest()::webVttKeepsDialogueAfterVisualSpacing,
            SubtitleCharsetTest()::webVttPlaybackPreservesMetadataAndCueText,
            SubtitleCharsetTest()::assNeedsTimedDialogueInTheEventsSection,
            SubtitleCharsetTest()::lateDialogueAfterLongMetadataIsStillDetected,
            SubtitleServiceTest()::longSubtitleHeadersSurviveDownloadAndOfflineReuse,
            SubtitleServiceTest()::bomlessUtf16DownloadsKeepOriginalBytesAndReuseOffline,
            SubtitleCharsetTest()::bomlessUtf16WithLongChineseTextUsesCueByteOrder,
            SubtitleCharsetTest()::utf16ClockAloneDoesNotValidateDamagedOrUntimedText,
            SubtitleCharsetTest()::unicodeSubtitlesRespectBomAndStrictDecoding,
            SubtitleCharsetTest()::previewKeepsArrowsAndNumbersInUnnumberedCues,
            SubtitleCharsetTest()::previewDistinguishesSrtIndicesFromNumericDialogue,
            SubtitleCharsetTest()::previewKeepsDialogueInWebVttAndAssWithoutCueMetadata,
            SubtitleCharsetTest()::previewTreatsEventsInsideTimedCuesAsDialogue,
            SubtitleCharsetTest()::previewSkipsEntireWebVttMetadataBlocks,
            SubtitleCharsetTest()::previewReadsAssTextFromTheDeclaredEventsFormat,
            SubtitleCharsetTest()::assPreviewSkipsDrawingsWithoutLosingTheNextDialogue,
            SubtitleCharsetTest()::assPreviewKeepsTextAroundLongInlineDrawings,
            SubtitleCharsetTest()::previewFindsAssDialogueAfterLongHeadersAndComments,
            SubtitleCharsetTest()::previewSkipsLongVttNotesWithoutLosingTheFirstCue,
            SubtitleCharsetTest()::previewKeepsComparisonsAndLiteralBrackets,
            SubtitleCharsetTest()::previewShowsOnlyThreeLinesAfterSubtitleBreaks,
            SubtitleCharsetTest()::previewDecodesEntitiesOnceAndSkipsVttCueTags,
            SubtitleCharsetTest()::platformTextKeepsLineBreaksAndUnrecognizedMarkup,
            SubtitleCharsetTest()::systemPlayerDistinguishesMissingSrtFromDamagedZip,
            SubtitleCharsetTest()::zipPreviewPreservesEntryAndChecksRemainder,
            SubtitleCharsetTest()::localZipRequiresTheEndRecordBeforeShowingOrExtractingEpisodes,
            SubtitleCharsetTest()::zipNamesPreferUtf8AndSupportLegacyChineseWithoutChangingContents,
            SubtitleCharsetTest()::zipNamesRejectInvalidUtf8FlagsAndUnsafeTrailingEntries,
            SubtitleCharsetTest()::previewShowsDialogueAndKeepsTimingAndMarkupOnDisk,
            SubtitleCharsetTest()::mislabeledSubtitlesUseTheDetectedPlaybackFormat,
            SubtitleCharsetTest()::mislabeledZipEntryKeepsItsOriginalBytesNameAndEncoding,
            SubtitleCharsetTest()::archiveEntriesReuseOnlyTheirOwnTrackAndEncoding,
            SubtitleCharsetTest()::editingAnotherZipEntryDetectsItsOwnEncoding,
            SubtitleCharsetTest()::archiveEditsCannotDuplicateAnotherLoadedEntry,
            SubtitleCharsetTest()::repeatedDocumentsRefreshOnlyTheirOwnTrack,
            SubtitleCharsetTest()::missingDocumentUrisDoNotGroupUnrelatedTracks,
            SubtitleCharsetTest()::replacementRollsBackAndRejectsStaleDrafts,
            MpvOptionsTest()::subtitleSlidersOnlyWriteChangedPropertiesAndNeverLogSpeed,
            MpvOptionsTest()::playbackLogCoalescesBurstsAndReportsTheLastValue,
            MpvOptionsTest()::reloadAndPartialFailureReplayAllPlaybackOptions,
            SecondarySubtitleTest()::secondaryPositionClearsTheToolbarAndResetsWhenHidden,
            SecondarySubtitleTest()::refreshingAnExternalTrackOnlyClearsTheRemovedSecondary,
            SecondarySubtitleTest()::failedImportKeepsTheHiddenPairAttached,
            SecondarySubtitleTest()::hiddenImportRestoresBothLayersOnFailureAndOnlyRevealsSelectedFiles,
            SecondarySubtitleTest()::failedReplacementRestoresTheOriginalPrimaryEvenIfCleanupFails,
            SecondarySubtitleTest()::onlyDistinctTracksCanBeSecondary,
            SecondarySubtitleTest()::externalSecondaryFollowsFileAcrossTrackRenumbering,
            SecondarySubtitleTest()::streamRetriesKeepTheOriginalSecondaryUntilTracksAreReady,
            SecondarySubtitleTest()::resetWaitsForTracksAndDiscardsTheOutgoingSecondary,
            SecondarySubtitleTest()::turningSubtitlesOffCancelsADeferredReset,
            SecondarySubtitleTest()::disablingSubtitlesCancelsPendingSecondaryRestore,
            SecondarySubtitleTest()::indexedCueRecoveryBoundsLocalReadsAndSkipsStreams,
            SecondarySubtitleTest()::sharedDelayFollowsBothTracksAndResetsToZero,
            VideoOutputTraceTest()::mpvWaitsForFrameMetadataAndStopsPollingAfterTheFirstFrame,
            VideoOutputTraceTest()::lateVideoCanStillReportAfterBufferingWithoutRepeatedRapidProbes,
            VideoOutputTraceTest()::platformCallbacksAreScopedToEachBackendAndSurface,
            PlaybackRecoveryTest()::terminalEventsDoNotBecomeStartupTimeouts,
            PlaybackRecoveryTest()::losingPlatformSurfaceReleasesBeforeSavingTheFinalPosition,
            PlaybackRecoveryTest()::losingPlatformSurfaceKeepsLastProgressIfTheClockIsUnavailable,
            PlaybackRecoveryTest()::seekBufferingKeepsPauseActionUntilActuallyPaused,
            PlaybackRecoveryTest()::streamReopenSkipsMissingSubtitlesAndFindsTheNewTrackId,
            PlaybackRecoveryTest()::seekRestoresReencodedSubtitleAfterMpvDropsTheTrackList,
            PlaybackRecoveryTest()::seekSubtitleFallbackRespectsOffAndTrackChanges,
            PlaybackRecoveryTest()::streamReopenNeverReusesAMissingExternalSubtitleId,
            PlaybackRecoveryTest()::openAndReopenHaveIndependentTimeouts,
            PlaybackRecoveryTest()::missingDataDoesNotChoosePlatform,
            PlaybackRecoveryTest()::retriesTruncatedEofOnlyWithTransportEvidence,
            PlaybackRecoveryTest()::prefetchDoesNotStallAnAdvancingClock,
            PlaybackRecoveryTest()::retriesAreBoundedUntilPlaybackAdvances,
            PlaybackRecoveryTest()::oldPathsCannotReattachToNewBackend,
            PlaybackRecoveryTest()::missingPieceArrivalAutoResumesOnlyWhenUnpausedAndForbidsFallback,
            PlatformSrtTest()::cuesClearInGapsAndFollowSeeksInBothDirections,
            PlatformSrtTest()::missingBlankLinesDoNotLeakSequenceNumbersOrFollowingCues,
            PlatformSrtTest()::consecutiveNumberAsOnlyDialogueSurvivesMissingSeparator,
            PlatformSrtTest()::unnumberedCuesKeepNumericDialogueAndArrows,
            PlatformSrtTest()::normalSpeedAfterPauseResetsTheVideoAndSubtitleClock,
            PlatformSrtTest()::longWaitRechecksTheMediaClockBeforeChangingTheCue,
            PlatformSrtTest()::speedSyncUsesTheCurrentDecoderRateAndSkipsRedundantWrites,
            PlatformSrtTest()::delayMovesBothCueBoundariesAndResetUsesTheSamePosition,
            PlatformSrtTest()::overlapsSurviveShortCuesAndInvalidBlocks,
            PlatformSrtTest()::switchingAtTheSamePositionAndLateImportsRespectSelection,
            PlatformSrtTest()::replacementKeepsThePreviousCueAndFileOnFailure,
            ::containerIndexHandlesTwoEntryElstSampleAAndFallbacks,
            ::largeTailMoovUsesBoundedReadsAndExactOffsets,
            ::continuousPlayableTruncatesAtAudioGapAndCoversKeyframeOnSeek,
            ::verifiedTailNeedsExactCoverageOfRemainingPlayback,
            BandwidthAndDiagnosticsTest()::verifiedTailReleasesBandwidthWithoutMaskingOtherPlaybackOrBlockedReads,
            ::previewSlotSchedulerSkipsBlockedSlot370AndAutoFillsWhenVerified,
            ::previewSlotYieldRetryCapIndependentAndFixedSlotMapping,
            ::previewDecoderFailuresRetryOnlyMissingSlots,
            PlaybackPieceWindowTest()::unregisteredDualTrackReadsNeverClaimDeadlines,
            PlaybackPieceWindowTest()::cancelledDualTrackReadsReleaseOnlyTheirExtraDeadlines,
            PlaybackPieceWindowTest()::dualTrackSampleBKeepsVideo336AndAudio477WithoutPromotingGap,
            PlaybackPieceWindowTest()::rollingPreviewCapsActiveMissingTargetsInsteadOfFloodingAll,
            VerifiedTargetRateTest()::countsEachFinishedTargetOnceAcrossWindowUpdates,
            VerifiedTargetRateTest()::scanLimitAndPausedNetworkDoNotImplyCompletion,
            VerifiedTargetRateTest()::previewCompletionsAreIsolatedAndDeduplicatedWithinASample,
            VerifiedTargetRateTest()::preservesFinalShortPieceAndExcludesAbandonedTargets,
            BandwidthAndDiagnosticsTest()::bandwidthCoordinatorHysteresisRestoreAndUserOverrideSafety,
            BandwidthAndDiagnosticsTest()::relaxingPlaybackRestoresIntermediateLimitsBeforeDroppingTheOverride,
            BandwidthAndDiagnosticsTest()::resumeRequestKeepsTheOriginalLimitAcrossLateCallbacks,
            BandwidthAndDiagnosticsTest()::diagnosticsNeverFabricatePeerAvailabilityAndKeepBackgroundIsolated,
            TorrentCardStateTest()::publishesFirstRecordsBeforeSelectionsAreRestored,
            TorrentCardStateTest()::retainsSelectedRecordsOnlyWhileTheyExist,
            SharedFilePieceTest()::snapshotsFlushOnlyWhenFilesCanUsePartStorage,
            SharedFilePieceTest()::onlyVerifiedSharedBoundariesWithBackingFilesQualify,
            SharedFilePieceTest()::restoredSubtitleChecksOnlyPersistedSharedSlots,
            SharedFilePieceTest()::pausedSnapshotUsesOnlyAvailableBytesAtVerifiedBoundaries,
            SharedFilePieceTest()::pausedSnapshotProbesOnlySelectedFilesSharingVerifiedPieces,
            SharedFilePieceTest()::pausedPlaybackPinsSubtitlesWithoutChangingTheirStorage,
            SharedFilePieceTest()::resumingSkipsOnlyThePinnedSubtitleWithIncompletePartData,
            SharedFilePieceTest()::resumeStillChecksStandaloneAndPartiallyBackedFiles,
            SharedFilePieceTest()::restoredSlotsIncludeAllIgnoredRangesButNotPadding,
            SharedFilePieceTest()::restoredSubtitleRequiresItsLastByteAtTheMappedSlot,
            SharedFilePieceTest()::readOnlyTargetBytesAndRejectTruncation,
            SharedFilePieceTest()::partialBuffersCannotSatisfyAnotherFileOrCaptureNativeAlerts,
            SharedFilePieceTest()::interleavedNativeErrorsAreRateLimitedIndependently,
            PiecePoolTest()::recyclesOnlyEvictedMatchingIdleBuffer,
            SearchRuleExtensionTest()::postBodiesAndPagingAreBounded,
            SearchRuleExtensionTest()::xmlAndRssPreserveFieldStructure,
            SearchRuleExtensionTest()::lazyDetailsStayOnOrigin,
            SearchRuleExtensionTest()::newSearchSourcesExtractExpectedFields,
            AggregateSearchTest()::searchHeaderShowsOnlyRelevantSourceNotices,
            AggregateSearchTest()::pendingLinksRemainDistinctUntilResolvedAndFiltersPreserveUnknownCounts,
            AggregateSearchTest()::magnetEmptyStatesSeparateFilteredRowsFromFailedSearches,
            AggregateSearchTest()::resultActionsKeepFullMagnetOnlyForDownload,
            AggregateSearchTest()::retriesPreserveUnrelatedPageCursors,
            ::subtitleLabelsRespectScriptBeforeRegion,
            ::chineseSubtitleFiltersPreserveUnspecifiedResults,
            ::compactChineseSubtitleTagsStayInFilters,
            ::chineseSubtitleNamesShareFiltersWithLanguageCodes,
            ::chineseSubtitleAliasesRequireWholeLanguageFields,
            BrowserLinksTest()::snifferRecognizesMagnetPathsWithoutChangingNavigation,
            BrowserLinksTest()::snifferRequiresExactHashFieldsAndNormalizesDuplicates,
            BrowserLinksTest()::snifferUsesLocalTitleAndOneUnambiguousSize,
            BrowserLinksTest()::snifferDropsAmbiguousSizesAndUnsafeLabels,
            BrowserLinksTest()::browserRejectsUnsafeRoutesAndEncodesTemplateQueries,
            BrowserLinksTest()::browserLayoutFollowsTheSessionWithoutRestartingNavigation,
            BrowserLinksTest()::browserKeepsOriginalKeywordWhenSwitchingSites,
            BrowserLinksTest()::browserLimitsAutomaticNavigationToTheCurrentSite,
            BrowserLinksTest()::browserOpensTypedAddressesWithoutSearchingThem,
            BrowserLinksTest()::defaultSitesPrioritizeGeneralAndCodeSearch,
            BrowserLinksTest()::savedSitesDropOnlyUnmodifiedRetiredDefaults,
            BrowserLinksTest()::browserLimitsAndCanonicalizesSharedLinks,
            BrowserLinksTest()::snifferResultsAreClearedWhenLeavingThePage,
            BrowserLinksTest()::browserAllowsVpnFakeIpAndBlocksLocalLanAddresses,
            BuiltinRulesTest()::keywordAndVariantLookupsKeepPerSourcePagination,
            ::previewProgressCountsOnlyTargetBlocksAndVerification,
            ::restoredSamplesSkipDownloadsAndDuplicateFrames,
            SourceNetworkTest()::wifiOnlyRequiresAnUnambiguousDefaultTransport,
            WorkCodeTest()::searchAcceptsOneUniqueCodeAndKeepsMultipartNumbers,
            WorkCodeTest()::mediaLabelsDoNotBecomeCodesInsideTitles,
            WorkCodeTest()::pastedMultipartFilenamesKeepDistinctParts,
            HashNormalizerTest()::brokenDisplayNameDoesNotDiscardTrackersOrWeakenHashChecks,
            ::cancelledReadLogsDebugAndTimeoutLogsWarning,
            ::aboutDiagnosticsIncludeEachDownloadWithoutRawIds,
            ::periodicDownloadSamplesAreRateLimitedAndReportIsNumeric,
            FilePrioritySelectionTest()::playingAnAlreadySelectedFileOnlyChangesThePieceWindow,
            FilePrioritySelectionTest()::pausingKeepsOnlyThePlayingFileAndDisablesBackgroundPieces,
            FilePrioritySelectionTest()::addingPlaybackSubtitlesOrCoverStillUpdatesNativeFiles,
            ::tailMoovSchedulesHeadAndActualIndexTogether,
            ::splitPreviewSamplingPreservesPreviousOutput,
            PlaybackPieceWindowTest()::missingTailAndBlockedReadsStayUrgentAcrossBitfieldBoundaries,
            PlaybackPieceWindowTest()::bookendsCoverFourMiBEvenWhenFileIsUnaligned,
            PlaybackPieceWindowTest()::previewExpandsOnlyForMissingBookends,
            PlaybackPieceWindowTest()::interleavedTracksShareDeadlineSlotsAndRefillVerifiedPieces,
            PlaybackPieceWindowTest()::mixedTracksKeepBothQuotasAndTheEarlierSharedDeadline,
            PlaybackPieceWindowTest()::sharedPrefetchCountsDistinctBytesAndStopsWhenPaused,
            PlaybackPieceWindowTest()::playbackWindowUsesBitrateWithinByteBoundsAndAtLeastThreePieces,
            PlaybackPieceWindowTest()::startupProbeKeepsTheSeedUntilTheDownloadSelectionIsRestored,
            PlaybackPieceWindowTest()::blockedReadsIsolatePinnedPiecesAndRestoreSelection,
            PlaybackPieceWindowTest()::lowBufferKeepsBothTracksAndReleasesWithoutTimedWork,
            PlaybackPieceWindowTest()::realRangeClearsTheSeekHintAndIgnoresOlderGenerations,
            PlaybackPieceWindowTest()::blockedPlaybackReadsRetainImmediateDeadlinesAcrossFallbackWindows,
            PlaybackPieceWindowTest()::blockedPreviewDropsDeadlinesAndResumesOnlyMissingPiecesWithinBudget,
            PlaybackPieceWindowTest()::previewClosedOfflineCannotRestartFromALateResponse,
            PlaybackPieceWindowTest()::playbackTakesOverBeforePreviewRevocationRechecksDemand,
            PlaybackPieceWindowTest()::playbackIgnoresPreviewReadsAndRollingPlansUntilTheLastSessionCloses,
            PlaybackPieceWindowTest()::cachedRunStillPrefetchesPastTheBoundaryAndLimitsTimedPieces,
            PiecePriorityPlanTest()::pinnedFocusUsesLowAndRestoresBookendsAndDefaultPriorities,
            PiecePriorityPlanTest()::temporaryFocusOnlyChangesUrgentPieces,
            PiecePriorityPlanTest()::removingSelectionRetainsSharedBoundaryAndPausesLastFile,
            ::torrentVideoTypesMatchTheEngineAndKeepCompanions,
            ::torrentDefaultSelectionStillSkipsTrailersAndPadding,
            PiecePriorityPlanTest()::singleVideoKeepsOnlyItsOwnCompanions,
            PiecePriorityPlanTest()::automaticTextSubtitlesRespectThePlaybackSizeLimit,
            PiecePriorityPlanTest()::textSubtitleLimitDoesNotChangeOtherCompanionsOrSmallFiles,
            PiecePriorityPlanTest()::companionsPreferTheLongestMatchingVideoStem,
            PiecePriorityPlanTest()::missingOrUnplayableSiblingDoesNotHideSubtitles,
            PiecePriorityPlanTest()::mixedCaseSubtitlesUseTheMostSpecificUnambiguousVideo,
            PiecePriorityPlanTest()::playbackFileOutranksOtherFilesAndRestoresAfterPlayback,
            PiecePriorityPlanTest()::legacyMigrationSelectsOnlyFilesOverlappingVerifiedPieces,
            PiecePriorityPlanTest()::focusLingersForTwoAndAHalfSecondsAfterPiecesAreVerified,
            PiecePriorityPlanTest()::companionPiecesKeepPlaybackRankInsteadOfFive,
            PlaybackFileRecoveryTest()::manualRetryRecognizesPausedNativeHandleWithoutErrorCode,
            PlaybackFileRecoveryTest()::fileAndTorrentSignalsShareOneBoundedRetry,
            PlaybackFileRecoveryTest()::previewHandoffWaitsForPlaybackWithoutMovingTheDeadline,
            PlaybackFileRecoveryTest()::handoffCancelsOnPausePolicyChangeOrNativeRecovery,
            PlaybackFileRecoveryTest()::playbackRecoverySkipsPermanentErrorsAndStaleAlerts,
            HybridMetadataTest()::hybridImportFindsTheOtherPendingHandleInEitherOrder,
            HybridMetadataTest()::hybridImportRejectsPartialAndAmbiguousHandleMatches,
            TrackerTiersTest()::flattensPublicAndUnknownButPreservesPrivateTiers,
            TrackerTiersTest()::onlyMultiTrackerPrivateTorrentsRequireSequentialAnnounce,
            TrackerTiersTest()::restoreWaitsForPolicyAndFileChecksThenAnnouncesOnce,
            TrackerTiersTest()::restoreSkipsPrivatePausedCompleteAndConnectedTasks,
            PiecePoolTest()::reusesMostRecentlyReleasedPiece,
            PiecePoolTest()::evictsOnlyWhenNewBufferFitsWithinByteLimit,
            PlaybackBlockRetryTest()::onlySlowFullyRequestedLargePiecesRetryWithAnotherSource,
            PlaybackBlockRetryTest()::progressAndNewReadsRestartObservationWithoutBypassingCooldown,
            PlaybackBlockRetryTest()::refreshPreservesWindowAndSkipsSupersededOrCompetingReads,
            PlaybackBlockRetryTest()::singleDeadlineStallCanRecoverWithoutDiscardingPlaybackDemand,
            PlaybackBlockRetryTest()::smallReservedTailDoesNotWaitForAProductiveRetry,
            PlaybackBlockRetryTest()::releasedReservationDoesNotHideAnUnchangedTail,
            PlaybackBlockRetryTest()::tailObservationResetsOnGapsAndHealthyTransfers,
            PlaybackBlockRetryTest()::tailRecoveryRearmsWhenDroppingAnotherDeadline,
            PlaybackBlockRetryTest()::tailRecoveryRearmsOnceForUnfinishedUntimedPrefetch,
            PlaybackBlockRetryTest()::zeroDeadlinePrefetchYieldsToTheReaderButCompetingReadsDoNot,
            PlaybackBlockRetryTest()::largerTailsRequireASecondStallAfterRealProgress,
            PlaybackBlockRetryTest()::tailRecoveryReleasesDeadlinesAndRestoresTheLatestPriorities,
            PlaybackBlockRetryTest()::seedRetentionKeepsOverlappingWindowsAndRetriesIndependent,
            PlaybackBlockRetryTest()::seedRetentionRestoresTheSessionAfterTheLastRecovery,
            PlaybackBlockRetryTest()::samePieceSeeksKeepTailRecoveryWithoutExtendingIt,
            PlaybackBlockRetryTest()::onlyRetainedMpvProbeCanRecoverAfterSeek,
            PiecePoolTest()::idlePreviewSlotDoesNotBlockAnotherPreviewAndFailedReadsAreDiscarded,
            ProbeBudgetTest()::largePiecesAllowHeadAndTailAndCountEachMissingPieceOnce,
            ProbeBudgetTest()::probeTailNeedsRecentProgressAndAnotherSource,
            ProbeBudgetTest()::probeTailReusesOneWaitAndHonorsCancellation,
            ProbeBudgetTest()::probeAllowsLocatedIndexButBoundsOtherReads,
            ResumePeersTest()::onlyRecentPublicDownloadsRestorePeers,
            ResumePeersTest()::resumeRequiresSustainedPayloadWithoutFailures,
            ResumePeersTest()::offlineSnapshotsDoNotExtendPeerLifetime,
            ResumePeersTest()::liveSamplesReplaceOrRejectCachedPeers,
            ResumePeersTest()::rankedResumePeersIncludeFastAlternatesWithinTheBound,
            ResumePeersTest()::resumeProbeSkipsMissedSamplesAndStopsAfterOneMinute,
            ResumePeersTest()::resumeHitCountsOnlyMatchingEndpointsAndNeverPrintsAddresses,
            ResumePeersTest()::peerTimestampIsBoundToProgressAndBackup,
            ProbeBudgetTest()::headAndTailPiecesDoNotConsumeTheSamplingBudget,
            PreviewBlockCacheTest()::alignsReadsAndServesNearbyDecoderReadsFromCache,
            PreviewBlockCacheTest()::honorsTorrentPieceBoundariesAndFileTail,
            PreviewBlockCacheTest()::evictsLeastRecentlyUsedBlockAndRetriesIncompleteLoads,
            PreviewBlockCacheTest()::reusesEvictedBuffersWithoutCarryingOverLoadedSegments,
            PreviewBlockCacheTest()::recycledBlockRetriesIncompleteReadsAndClipsTheFileTail,
            PreviewBlockCacheTest()::shortTailBufferCannotBackAnEvictedFullBlock,
            PreviewFrameCacheTest()::deletesOnlyFrameImagesMissingFromTheManifest,
            PreviewFrameCacheTest()::keepsListedFramesAndToleratesAnUnreadableDirectory,
            PreviewFailureTest()::guidesPlaybackWhenPlatformDecoderRejectsLimitedContainers,
            PreviewFailureTest()::keepsPreviewReadAndTimeoutFailuresRetryable,
            ::coverRejectsDarkAndSolidFrames,
            BookshelfCoversTest()::acceptsOnlyOneCodeFromSelectedVideosAndTitle,
            BookshelfCoversTest()::localAndUnavailableTasksDoNotStartLookups,
            BookshelfCoversTest()::lookupChecksProfileAndCoalescesRepeatedCards,
            BookshelfCoversTest()::failureKeepsPlaceholderAndCancellationPropagates,
            ::playbackInterpolationIsMonotonic,
            ::readsContainerKeyframePositions,
            ::seekBoundarySkipsFinishedSegmentsButKeepsTheRequiredKeyframe,
            ::thinsDenseKeyframeIndexEvenly,
            ::samplingKeepsBothAxesStrictlyMonotonic,
            ::snapSegmentsTrimPieceAndUseKeyframe,
            ::offsetAtInvertsTimeInterpolation,
            OnlinePlaybackTest()::historyKeepsWorkAndOriginButNotTemporaryUrls,
            OnlinePlaybackTest()::templateAndVideoTagsKeepRequestsWithinConfiguredHosts,
            OnlinePlaybackTest()::resumeFetchesANewManifestForTheSameWork,
            OnlinePlaybackTest()::challengeRequiresUserAndRechecksTheVideoOrigin,
            OnlinePlaybackTest()::verificationRejectsUnrelatedNavigationAndLateResults,
            OnlinePlaybackTest()::onlyDistinctVideosRequireAChoice,
            OnlinePlaybackTest()::cancelledVideoChoicesCannotStartTheNextPlayback,
            OnlineHlsTest()::rewritesRedirectedVodAndLoadsOnlyRequestedSegments,
            OnlineHlsTest()::rejectsUnsafeOrUnsupportedPlaylists,
            OnlineHlsTest()::rejectsNonTransportStreamAndTruncation,
            OnlineHlsTest()::revocationCancelsPendingSegment,
            ::staleBlockedReadCancelsOnlyWhenWaitingPastGrace,
            ::verifiedReadsLeaveTheNetworkWaitWithoutCancellingDelivery,
            ::completedReadsAreNotCutDuringASeekRecheck,
            ::committedReadRecoveryRequiresAllConditions,
            ::samePieceSeekRetainsCommittedRead,
            ::committedSeekInsideDeliveredBytesKeepsTheWaitingResponse,
            ::deliveredSeekRangeIsHalfOpenAndResponseRelative,
            ::continuationStopsAtReplacementOrEpochChange,
            ::staleReconnectRequiresSameOffsetWithinWindow,
            ::rejectedReconnectWithoutTargetGetInterruptsOnlyItsSeek,
            ::unrelatedRequestsDoNotSignalAnInterruptedSeek,
            ::reopensAtMostOncePerSeek,
            ::compactTrackLabelsKeepSuffixAndDistinguishCollisions,
            ::playerControlsWrapBeforeClippingSpeed,
            ::quickVisibilityOnlyChangesTheAttachedSubtitleLayers,
            ::quickVisibilityRollsBackIfTheSecondLayerFails,
            ::hiddenTrackPollDoesNotReenableThePair,
            ::previewUsesThePlatformSubtitleSizeAcrossSliderSteps,
            ::quickSubtitleToggleRestoresThePrimaryOrOpensThePicker,
            ::quickSubtitleToggleRestoresBothFilesAcrossTrackIdChanges,
            ::quickSubtitleToggleNeverAssignsTheSameTrackTwice,
            ::subtitleHeadingsKeepRoomForLargeActions,
            ::subtitleLabelsDisambiguateLanguageAndMissingMetadata,
            ::subtitleLabelsKeepLongSelectionKeysOutOfTheDisplay,
            ::quickJumpSnapKeepsDirectionAndStepLimit,
            ::downloadHintStaysWithTitleUntilFadeEnds,
            ::downloadHintYieldsToGesturesAndRequiresActivePlayback,
            ::preciseSubtitleTimingAcceptsOnlyBoundedMilliseconds,
            ::platformSyncRequiresASelectedAppTimedTrack,
            ::onlineActionsFollowTheCurrentSubtitleBackend,
            ::subtitleNudgesPreservePrecisionAndStopAtBothLimits,
            ::queuedSubtitleStepsUseThePreviousResult,
            HashNormalizerTest()::skipsUnreadableNamesAndKeepsTheFirstUsableOne,
            HashNormalizerTest()::decodesAndDeduplicatesHttpWebSeeds,
            HashNormalizerTest()::acceptsEncodedHostsAndIpv6AndRejectsInvalidPeers,
            HashNormalizerTest()::capsUniqueHintsAfterValidation,
            ShortMagnetTest()::dropsTrackersPasskeysAndOtherParameters,
            ShortMagnetTest()::canonicalizesBase32AndMixedCase,
            ShortMagnetTest()::rejectsInvalidOrAmbiguousMagnets,
            ShortMagnetTest()::ignoresUnencodedOrIncompleteDisplayNames,
            ShortMagnetTest()::preservesV2Only,
            ShortMagnetTest()::preservesHybridSwarmAliases,
            PreviewPlaybackTest()::previewUsesOriginalIndexAndFileNameEvenInSparseLists,
            PreviewPlaybackTest()::missingOrInvalidPreviewDoesNotFallBackToAnotherFile,
            SettingsLayoutTest()::portraitSettingsReserveTheFloatingBarAndAdaptToTextScale,
            SettingsLayoutTest()::groupedRowsIncludeDividersAndOnlyPromoteWhenBothGroupsFit,
            SourceReviewTest()::magnetDatesParseStrictly,
            SourceReviewTest()::magnetSortUsesSeedersThenEpochDayStably,
            SourceReviewTest()::debugProviderUsesOnlyExistingFlagFile,
            SourceReviewTest()::pagerMarksIncompleteFlowInterrupted,
            SourceReviewTest()::pagerMarksUpstreamAndFactoryExceptionsInterrupted,
            SourceReviewTest()::pagerKeepsPartialResultsAfterLinkageError,
            SourceReviewTest()::pagerStopsAutomaticPagingOnEmptyOrDuplicatePage,
            SourceReviewTest()::pagerRefreshCancelsOldRequest,
            SourceReviewTest()::clearingSearchDropsPartialResultsAndStopsPagingUntilNextSearch,
            SourceReviewTest()::routeHandoffsAreBoundedAndConsumedOnce,
            SourceReviewTest()::recentSearchesKeepNewestAndDropDuplicates,
            SourceReviewTest()::numberResultSharesShortMagnetWithoutNeedingProfile,
            SourceReviewTest()::sourceActionsUseAvailableOriginsAndCategories,
            SourceReviewTest()::builtinSearchLabelsFollowActiveRuleOrigin,
            SourceReviewTest()::publicDhtLabelsOnlyMatchKnownDirectHosts,
            MagnetTextTest()::extractsMixedNamesAndDeduplicatesEquivalentHashes,
            MagnetTextTest()::unreadableNamesFallBackToPastedTitlesWithoutChangingLinks,
            MagnetTextTest()::keepsOriginalMagnetOptionsAndAcceptsV2Topics,
            ParseQueueTest()::remainsSubscribedWithNoScreenAndReleasesOnCompletion,
            ParseQueueTest()::batchLimitsAreSharedAndPartialPinPreservesUnfinishedRows,
            ParseQueueTest()::stopRetryAndSharedWaitersDoNotInterfere,
            SourceReviewTest()::retryAfterExpiryIsSourceLocal,
            SourceReviewTest()::sourceRetryPreservesSuccessfulMagnets,
            SourceNetworkTest()::sourceIpv4RejectsNonPublicRanges,
            SourceNetworkTest()::sourceIpv6RejectsSpecialAndMappedPrivateAddresses,
            SourceNetworkTest()::sourceDnsRejectsMixedOrReboundAnswers,
            SourceNetworkTest()::vpnDnsAcceptsFakeAddressesOnlyForDomainLookupsOnTheTunnel,
            SourceNetworkTest()::vpnDnsStillRejectsEveryMixedPrivateAnswer,
            SourceNetworkTest()::vpnRouteRequiresAnApprovedHttpsSourceOnEachHop,
            SourceNetworkTest()::imageVpnScopeIncludesRuleHostsButDoesNotTrustExternalRedirects,
            SourceNetworkTest()::exactSubtitleOriginsRequireMatchingHttpsHostAndPort,
            SourceNetworkTest()::publicCacheOnlyResolvesFixedEndpointsForPublicV1,
            SourceNetworkTest()::unboundClientRejectsSyntheticDnsEvenWithCustomResolver,
            SourceNetworkTest()::sourceUrlRequiresHttpsUnlessExplicitlyAllowed,
            SourceNetworkTest()::sourceRedirectScrubsCrossOriginHeaders,
            SourceNetworkTest()::sourceRedirectCapsHopsAndRejectsPrivateDestinations,
            SourceNetworkTest()::sourceDiagnosticsOmitSensitiveRequestData,
            SourceNetworkTest()::sourceRequestDiagnosticsKeepStatusAndHideAddresses,
            SourceNetworkTest()::sourceCookiesAndRetryIntervalsAreBounded,
            SourceNetworkTest()::retryAfterIsCappedAtFifteenMinutes,
            SourceNetworkTest()::sourceGetAppliesDefaultHeadersAndAllowsUserAgentOverride,
            SourceNetworkTest()::sourceGetRateLimitsOnlyTheSourceThatReceived429,
            SourceNetworkTest()::sourceGetKeepsCookiesOnSameOriginAndDropsThemAfterCrossing,
            SourceNetworkTest()::sourceGetRejectsTheSixthRedirect,
            SourceNetworkTest()::sourceGetMarksResponsesAtOrAboveByteLimit,
            SourceNetworkTest()::responseDecodesContentTypeBeforeHtmlMetaThenUtf8,
            SourceNetworkTest()::httpConnectUsesTheCheckedNumericAddress,
            RuleEngineTest()::rejectsMissingRuleFieldsAndOversizedInput,
            RuleEngineTest()::rejectsInvalidSourceNamespace,
            RuleEngineTest()::rejectsOversizedRegexAndCssRegexBypasses,
            RuleEngineTest()::rejectsIllegalTemplatesAndEncodesValues,
            RuleEngineTest()::extractsHtmlListUsingCssAndXpathAndKeepsUnknownHints,
            RuleEngineTest()::extractsDetailActorsAndMagnets,
            RuleEngineTest()::extractsJsonMagnetRowsAndActorsByEndpoint,
            RuleEngineTest()::additionalRequestsEncodeExtractedValuesAndRejectForeignHosts,
            RuleEngineTest()::regexDeadlineMapsToRuleBroken,
            RuleEngineTest()::sharedRegexBudgetRejectsManyRowsAndFields,
            RuleEngineTest()::detailDecodesGbkAndPreservesRuleUserAgent,
            RuleEngineTest()::detailDoesNotParseTruncatedPrimaryOrAuxiliaryPages,
            RuleEngineTest()::rejectsApibayPlaceholderAndZeroInfoHashes,
            RuleImportTest()::cardigannKeepsOnlyThePinnedKeywordBranch,
            RuleImportTest()::cardigannUsesPinnedProwlarrDefaults,
            RuleImportTest()::conversionReportListsUnsupportedTemplatesWithoutOutput,
            RuleImportTest()::convertedRevisionIncludesRuleContent,
            WorkCodeTest()::spacedMultipartSeparatorsPreserveSuffixes,
            WorkCodeTest()::normalizesCommonNumberForms,
            WorkCodeTest()::extractsEveryCompleteNumberWithoutMatchingPrefixes,
            RuleImportTest()::builtinRulesValidateAndMatchLicenseIndex,
            RuleImportTest()::torrentKittyExtractsExactWorkFromCapturedSearch,
            JavBusMediaTest()::javBusMagnetsUseExactCodesAndRespectTheBuiltinSwitch,
            JavBusMediaTest()::javBusRejectsUnrelatedDetailsAndRetriesOnlyFailedRows,
            JavBusMediaTest()::keywordPagesUseSameSiteDetailsAndClickableActors,
            JavBusMediaTest()::exactProfileRejectsWrongOrMissingCodesAndHonorsDisabledSources,
            JavBusMediaTest()::regeneratingMagnetRulesKeepsMediaAttribution,
            WorkMetadataTest()::tagsAndSamplesAreDistinctBoundedAndSourceBound,
            WorkMetadataTest()::optionalFieldsMergeWithoutMixingImageLists,
            WorkMetadataTest()::collectionLinksStayWithTheirOwnLabelsAndSource,
            WorkMetadataTest()::collectionPagesUseOnlyTheChosenSourceAndPath,
            WorkMetadataTest()::relatedNamesBypassCodeRecognition,
            ProfileFallbackTest()::onlyStandaloneCodeFormsCanBeFallbacks,
            ProfileFallbackTest()::fullProfileSkipsFallbackAndPartialProfileOnlyFillsGaps,
            ProfileFallbackTest()::missingAndFailedPrimariesUseExactCodeWithoutSendingRawText,
            BuiltinRulesTest()::everyBuiltinFilePassesRuntimeValidation,
            BuiltinRulesTest()::emptyLookupsRetryAndMirrorChangesBypassTheOldCache,
            BuiltinRulesTest()::badBuiltinDoesNotPreventOtherRulesFromReachingCatalog,
            BuiltinRulesTest()::catalogUsesSameSearchOrderForVisibleAndEnabledRules,
            BuiltinRulesTest()::catalogUpgradeKeepsSubscriptionsAndDisabledSources,
            BuiltinRulesTest()::builtinLoadPropagatesCancellation,
            BuiltinRulesTest()::catalogRetriesFailedInitializationAndCanReload,
            BuiltinRulesTest()::captureConvertsLinkageErrorAndPropagatesCancellation,
            BuiltinRulesTest()::crashLogKeepsBoundedStackTailWithoutRequestData,
            BuiltinRulesTest()::apkRuleComparisonRejectsMissingExtraAndChangedAssets,
            RuleSubscriptionTest()::verifiesSignedCanonicalManifestAndRejectsTampering,
            RuleSubscriptionTest()::switchesOriginsAndRollsBackWithoutReplacingTheBuiltin,
            RuleSubscriptionTest()::catalogPinsSignedUpdatesAndPreservesPreviousOnFailure,
            RuleSubscriptionTest()::catalogRequiresConfirmationForUnsignedUpdates,
            SourceMirrorsTest()::probesSignatureAndFailsOverToVerifiedMirror,
            DiscoverAggregationTest()::mergesWorkNumbersAcrossSourcesWithoutMergingUnknownTitles,
            DiscoverAggregationTest()::groupsActorsByNormalizedNameAndKeepsAlternateSources,
            CodeMagnetTest()::matchesAllTitleTokensAndMergesHashAliases,
            CodeMagnetTest()::multipartTitlesMatchOnlyTheRequestedPart,
            WorkProfileTest()::keepsTheFirstProfileAndFillsOnlyMissingFields,
            SourceCoverTest()::coverCacheKeyIsStableIsolatedAndRedacted,
        )
        tests.forEach { test ->
            test()
            println("PASS ${test.name}")
        }
        println("${tests.size} engine JVM checks passed")
    }
}

private fun diagnosticsKeepSanitizedEventsWithoutNativeLogcat() {
    DiagnosticLog.i("BtSubtitle", "Fetching https://example.invalid/sample.srt")
    DiagnosticLog.w("BtSource", "Request blocked token=example")
    val recent = DiagnosticLog.recentEvents().takeLast(2)
    check(recent.size == 2)
    check(recent[0].endsWith("[I][BtSubtitle] Fetching <URL>"))
    check(recent[1].endsWith("[W][BtSource] Request blocked <credential>"))
}

private fun coverRejectsDarkAndSolidFrames() {
    check(!coverLuminanceHasPicture(IntArray(256)))
    check(!coverLuminanceHasPicture(IntArray(256) { 220 }))
    check(!coverLuminanceHasPicture(IntArray(256) { if (it % 2 == 0) 0 else 20 }))
    check(coverLuminanceHasPicture(IntArray(256) { if (it % 2 == 0) 20 else 80 }))
}

internal fun assertEquals(expected: Any?, actual: Any?) {
    check(expected == actual) { "Expected $expected, got $actual" }
}

internal inline fun <reified T : Exception> assertThrows(action: () -> Unit): T {
    try {
        action()
    } catch (error: Exception) {
        if (error is T) return error
        throw error
    }
    error("Expected ${T::class.simpleName}")
}
