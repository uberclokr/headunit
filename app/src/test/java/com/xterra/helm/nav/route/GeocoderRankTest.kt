package com.xterra.helm.nav.route

import org.junit.Assert.assertEquals
import org.junit.Test

class GeocoderRankTest {

    private fun place(name: String, label: String = "", distKm: Double) =
        Place(name, label, 0.0, 0.0, "poi", distanceM = distKm * 1000)

    @Test
    fun singleTokenStaysNearestFirst() {
        val hits = listOf(
            place("Starbucks", "Salem, Oregon", 40.0),
            place("Coffee Cottage", "Newberg, Oregon", 12.0),
        )
        val out = Geocoder.rerank(hits, "coffee", 8)
        // Category search: pure distance order, name match irrelevant.
        assertEquals(listOf("Coffee Cottage", "Starbucks"), out.map { it.name })
    }

    @Test
    fun nameQueryBeatsCloserFuzzyNoise() {
        val hits = listOf(
            place("Reynold's Resort Road", "Washington", 120.0),
            place("Reynolds Dog Park", "Pennsylvania", 60.0),
            place("Reynolds Dog Resort", "2818 NE Rivergate St, McMinnville, Oregon", 300.0),
        )
        val out = Geocoder.rerank(hits, "Reynolds Dog Resort", 8)
        // The exact-name match leads despite being the farthest.
        assertEquals("Reynolds Dog Resort", out[0].name)
        // Fuzzy remainder keeps distance order.
        assertEquals(listOf("Reynolds Dog Park", "Reynold's Resort Road"),
            out.drop(1).map { it.name })
    }

    @Test
    fun strongMatchSurvivesTheLimitCut() {
        val noise = (1..10).map { place("Reynolds Lane $it", "Nearby", it.toDouble()) }
        val target = place("Reynolds Dog Resort", "McMinnville, Oregon", 500.0)
        val out = Geocoder.rerank(noise + target, "reynolds dog resort", 8)
        assertEquals("Reynolds Dog Resort", out[0].name)
        assertEquals(8, out.size)
    }

    @Test
    fun cityTokenMatchesViaLabelAndStopwordsDrop() {
        val hits = listOf(
            place("Reynolds Dog Resort", "Tualatin, Oregon", 50.0),
            place("Reynolds Dog Resort", "McMinnville, Oregon", 90.0),
        )
        val out = Geocoder.rerank(hits, "reynolds dog resort in mcminnville", 8)
        // "in" is a stopword; "mcminnville" matches the label → that branch wins.
        assertEquals("McMinnville, Oregon", out[0].label)
    }

    @Test
    fun strongGroupIsDistanceOrdered() {
        val hits = listOf(
            place("Dog Paw Daycare and Boarding", "Eugene, Oregon", 110.0),
            place("Big Dog Little Dog Boarding", "Federal Way, Washington", 190.0),
            place("Random Kennel", "Portland, Oregon", 5.0),
        )
        val out = Geocoder.rerank(hits, "dog boarding", 8)
        assertEquals(listOf(
            "Dog Paw Daycare and Boarding",
            "Big Dog Little Dog Boarding",
            "Random Kennel"), out.map { it.name })
    }
}
