package zed.rainxch.githubstore.feed

import zed.rainxch.githubstore.db.CandidateSignals
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeedCandidatePickerTest {

    private fun app(
        id: Long,
        stars: Int = 500,
        downloads: Long = 5_000,
        daysSinceRelease: Int = 60,
        starsPerDay: Double = 0.0,
        downloadsPerDay: Double = 0.0,
        topics: List<String> = emptyList(),
    ) = CandidateSignals(id, stars, downloads, daysSinceRelease, starsPerDay, downloadsPerDay, topics)

    // As many good Android apps as production had in December 2026.
    private val catalog: List<CandidateSignals> = Random(1).let { random ->
        (1L..7_000L).map { id ->
            app(id, stars = 50 + random.nextInt(5_000), downloads = 100L + random.nextInt(100_000), daysSinceRelease = random.nextInt(365))
        }
    }

    @Test
    fun `the same day always gives the same apps`() {
        fun ids(apps: List<CandidateSignals>) = FeedCandidatePicker.pick(apps, 20_816).map { it.id }.toSet()
        assertEquals(ids(catalog), ids(catalog.reversed()))
    }

    @Test
    fun `most of the list changes from one day to the next`() {
        val today = FeedCandidatePicker.pick(catalog, 20_816).map { it.id }.toSet()
        val tomorrow = FeedCandidatePicker.pick(catalog, 20_817).map { it.id }.toSet()
        assertEquals(FeedCandidatePicker.SIZE, today.size)
        assertTrue((today intersect tomorrow).size < today.size / 2, "${(today intersect tomorrow).size} apps stayed")
    }

    @Test
    fun `within a month nearly every good app has had a day`() {
        val seen = (0L until 30L).flatMap { day -> FeedCandidatePicker.pick(catalog, 20_816 + day).map { it.id } }.toSet()
        assertTrue(seen.size > catalog.size * 0.95, "only ${seen.size} of ${catalog.size}")
    }

    @Test
    fun `fast growing and freshly released apps are in on any day`() {
        val rising = app(100_001, stars = 400, starsPerDay = 80.0, downloadsPerDay = 300.0)
        val fresh = app(100_002, stars = 20_000, downloads = 900_000, daysSinceRelease = 0)
        for (day in 0L until 20L) {
            val ids = FeedCandidatePicker.pick(catalog + rising + fresh, 20_816 + day).map { it.id }.toSet()
            assertTrue(rising.id in ids, "the rising app is missing on day $day")
            assertTrue(fresh.id in ids, "the fresh app is missing on day $day")
        }
    }

    @Test
    fun `a few stars a day do not count as rising`() {
        assertEquals(0.0, FeedCandidatePicker.score(app(1, stars = 60, starsPerDay = 30.0)).rising)
        assertEquals(0.0, FeedCandidatePicker.score(app(1, stars = 5_000, starsPerDay = 2.9)).rising)
        assertTrue(FeedCandidatePicker.score(app(1, stars = 500, starsPerDay = 40.0)).rising > FeedCandidatePicker.score(app(1, stars = 50_000, starsPerDay = 40.0)).rising)
    }

    @Test
    fun `freshness fades within weeks and quality within months`() {
        val new = FeedCandidatePicker.score(app(1, daysSinceRelease = 0))
        val month = FeedCandidatePicker.score(app(1, daysSinceRelease = 30))
        assertEquals(new.quality, new.fresh)
        assertTrue(month.fresh < new.fresh * 0.05)
        assertTrue(month.quality > new.quality * 0.9)
    }

    @Test
    fun `topics keep only what tells apps apart`() {
        val apps = (1L..100L).map { id ->
            app(id, topics = listOfNotNull("android", "only-$id", "rss".takeIf { id <= 5 }))
        }
        val topics = FeedCandidatePicker.distinctiveTopics(apps)
        assertEquals((1L..5L).toSet(), topics.keys)
        assertEquals(listOf("rss"), topics.getValue(1))
    }
}
