package com.lagradost.desktop.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DashTimelineTest {

    private fun liveMpd(timelineBody: String, media: String = "seg-\$Time\$.m4s", timescale: Long = 1000L): String =
        """<MPD><Period><AdaptationSet><Representation id="1">
            |<SegmentTemplate media="$media" timescale="$timescale">
            |<SegmentTimeline>$timelineBody</SegmentTimeline>
            |</SegmentTemplate></Representation></AdaptationSet></Period></MPD>""".trimMargin()

    @Test
    fun parsesNormalManifest() {
        val mpd = liveMpd("""<S t="1000" d="2000" r="3"/>""")
        val tl = DashTimeline.parse(mpd)
        assertNotNull(tl)
        assertEquals(1, tl.tracks.size)
        val track = tl.tracks.first()
        assertEquals(7000L, track.newest(0L))
        assertEquals(listOf(3000L, 5000L), track.following(1000L, 2, 0L))
    }

    @Test
    fun acceptsSegmentCountAtExactLimit() {
        val mpd = liveMpd("""<S d="1" r="${DashTimeline.MAX_SEGMENTS - 1}"/>""", timescale = 1L)
        val tl = DashTimeline.parse(mpd)
        assertNotNull(tl)
        assertEquals(DashTimeline.MAX_SEGMENTS - 1, tl.tracks.first().newest(0L))
    }

    @Test
    fun rejectsRepeatJustAboveMaxSegments() {
        val mpd = liveMpd("""<S d="1" r="${DashTimeline.MAX_SEGMENTS}"/>""", timescale = 1L)
        assertNull(DashTimeline.parse(mpd))
    }

    @Test
    fun rejectsHugeRepeatWithoutOom() {
        val mpd = liveMpd("""<S d="1" r="50000000"/>""", timescale = 1L)
        assertNull(DashTimeline.parse(mpd))
    }

    @Test
    fun rejectsLongMaxValueRepeatWithoutOverflow() {
        val mpd = liveMpd("""<S d="1" r="${Long.MAX_VALUE}"/>""", timescale = 1L)
        assertNull(DashTimeline.parse(mpd))
    }

    @Test
    fun rejectsCumulativeEntriesExceedingMaxSegments() {
        val half = DashTimeline.MAX_SEGMENTS / 2
        val mpd = liveMpd("""<S d="1" r="$half"/><S d="1" r="$half"/>""", timescale = 1L)
        assertNull(DashTimeline.parse(mpd))
    }

    @Test
    fun skipsOversizedTrackWhileKeepingValidTrack() {
        val mpd = """
            <MPD><Period><AdaptationSet>
              <Representation id="bad">
                <SegmentTemplate media="bad-${'$'}Time${'$'}.m4s" timescale="1">
                  <SegmentTimeline><S d="1" r="50000000"/></SegmentTimeline>
                </SegmentTemplate>
              </Representation>
              <Representation id="good">
                <SegmentTemplate media="good-${'$'}Time${'$'}.m4s" timescale="1">
                  <SegmentTimeline><S t="10" d="2" r="2"/></SegmentTimeline>
                </SegmentTemplate>
              </Representation>
            </AdaptationSet></Period></MPD>
        """.trimIndent()
        val tl = DashTimeline.parse(mpd)
        assertNotNull(tl)
        assertEquals(1, tl.tracks.size)
        assertEquals("good", tl.tracks.first().id)
        assertEquals(14L, tl.tracks.first().newest(0L))
    }
}
