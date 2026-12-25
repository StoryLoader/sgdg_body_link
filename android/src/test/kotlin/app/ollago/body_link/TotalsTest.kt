package app.ollago.body_link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TotalsTest {
    private fun sum(vararg rows: Triple<Long, Long, Double>) = Totals.within(0, 1000, rows.toList())

    @Test
    fun nothingToAdd() {
        assertNull(sum())
        assertNull(Totals.within(10, 10, listOf(Triple(0L, 20L, 5.0))))
    }

    @Test
    fun piecesAddUp() = assertEquals(30.0, sum(Triple(0, 500, 10.0), Triple(500, 1000, 20.0))!!, 1e-9)

    @Test
    fun totalAndPiecesCountOnce() =
        assertEquals(100.0, sum(Triple(0, 500, 50.0), Triple(0, 1000, 100.0), Triple(500, 1000, 50.0))!!, 1e-9)

    @Test
    fun onlyTheStretchInsideCounts() = assertEquals(50.0, sum(Triple(-1000, 1000, 100.0))!!, 1e-9)

    @Test
    fun overlapCountsFromWhereTheFirstEnded() =
        assertEquals(60.0 + 20.0, sum(Triple(0, 600, 60.0), Triple(400, 800, 40.0))!!, 1e-9)

    @Test
    fun valuesWithoutLength() = assertEquals(7.0, sum(Triple(100, 100, 3.0), Triple(200, 200, 4.0))!!, 1e-9)
}
