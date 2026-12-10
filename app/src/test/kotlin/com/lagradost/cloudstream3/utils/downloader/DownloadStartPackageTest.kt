package com.lagradost.cloudstream3.utils.downloader

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadEpisodeMetadata
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadItem
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadResumePackage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Start-package resolution for fresh downloads, chosen mirrors, and explicit resumes. */
class DownloadStartPackageTest {

    private fun episodeMetadata(id: Int = 42): DownloadEpisodeMetadata =
        DownloadEpisodeMetadata(
            id = id,
            parentId = 7,
            mainName = "Example Show",
            sourceApiName = "ExampleProvider",
            poster = null,
            name = "Pilot",
            season = 1,
            episode = 1,
            type = TvType.TvSeries,
        )

    @Suppress("DEPRECATION")
    private fun videoLink(name: String, url: String): ExtractorLink =
        ExtractorLink(
            source = "ExampleProvider",
            name = name,
            url = url,
            referer = "",
            quality = Qualities.P1080.value,
            type = ExtractorLinkType.VIDEO,
        )

    @Test
    fun freshDownloadWithSuppliedLinksStartsFreshWithNullLinkIndex() {
        val freshLink = videoLink("Fresh Mirror", "https://mirror-a.example/video.mp4")
        val info = DownloadItem(
            source = "download/7",
            folder = "TVSeries/Example Show",
            ep = episodeMetadata(),
            links = listOf(freshLink),
        )

        val resolved = VideoDownloadManager.resolveStartPackage(info = info, pkg = null)

        assertEquals(DownloadResumePackage(info, null), resolved)
        assertNull(resolved?.linkIndex)
        assertEquals(listOf(freshLink), resolved?.item?.links)
    }

    @Test
    fun chosenMirrorWithSuppliedLinksIgnoresStaleFailedPackage() {
        val failedLink = videoLink("Broken Mirror", "https://broken.example/video.mp4")
        val stalePkg = DownloadResumePackage(
            item = DownloadItem(
                source = "download/7",
                folder = "TVSeries/Example Show",
                ep = episodeMetadata(),
                links = listOf(failedLink),
            ),
            linkIndex = 0,
        )
        val chosenMirrorLink = videoLink("Working Mirror", "https://working.example/video.mp4")
        val chosenInfo = DownloadItem(
            source = "download/7",
            folder = "TVSeries/Example Show",
            ep = episodeMetadata(),
            links = listOf(chosenMirrorLink),
        )

        val resolved = VideoDownloadManager.resolveStartPackage(info = chosenInfo, pkg = stalePkg)

        assertEquals(DownloadResumePackage(chosenInfo, null), resolved)
        assertNull(resolved?.linkIndex)
        assertEquals(listOf(chosenMirrorLink), resolved?.item?.links)
    }

    @Test
    fun suppliedInfoWithEmptyLinksReturnsNullWithoutFallingBackToStalePackage() {
        val failedLink = videoLink("Broken Mirror", "https://broken.example/video.mp4")
        val stalePkg = DownloadResumePackage(
            item = DownloadItem(
                source = "download/7",
                folder = "TVSeries/Example Show",
                ep = episodeMetadata(),
                links = listOf(failedLink),
            ),
            linkIndex = 0,
        )
        val emptyInfo = DownloadItem(
            source = "download/7",
            folder = "TVSeries/Example Show",
            ep = episodeMetadata(),
            links = emptyList(),
        )

        assertNull(VideoDownloadManager.resolveStartPackage(info = emptyInfo, pkg = stalePkg))
        assertNull(VideoDownloadManager.resolveStartPackage(info = emptyInfo, pkg = null))
    }

    @Test
    fun explicitResumePreservesSavedPackageAndLinkIndex() {
        val partialLink = videoLink("Mirror 1", "https://mirror-1.example/video.mp4")
        val backupLink = videoLink("Mirror 2", "https://mirror-2.example/video.mp4")
        val explicitResumePkg = DownloadResumePackage(
            item = DownloadItem(
                source = "download/7",
                folder = "TVSeries/Example Show",
                ep = episodeMetadata(),
                links = listOf(partialLink, backupLink),
            ),
            linkIndex = 1,
        )

        val resolved = VideoDownloadManager.resolveStartPackage(info = null, pkg = explicitResumePkg)

        assertEquals(explicitResumePkg, resolved)
        assertEquals(1, resolved?.linkIndex)
    }

    @Test
    fun nullInfoAndNullPackageReturnsNull() {
        assertNull(VideoDownloadManager.resolveStartPackage(info = null, pkg = null))
    }
}
