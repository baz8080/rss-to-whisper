package com.rsstowhisper.web

import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import org.hamcrest.Matchers.equalTo
import kotlin.test.Test
import kotlin.test.assertTrue

/** Over HTTP, because only Quarkus reads the names `SearchParameters` gives its query parameters. */
@QuarkusTest
@TestProfile(WordsRouteHttpTest.Fixture::class)
class SearchRouteHttpTest {
    @Test
    fun `the search page reads every filter from the query string`() {
        val page =
            given()
                .get(
                    "/search?q=one&duration=short&podcast=Show&collection=tech&tag=jvm&tag=kotlin" +
                        "&episodeType=full&year=2022&sort=oldest&page=2",
                ).then()
                .statusCode(200)
                .extract()
                .asString()

        val linkWithoutTheFirstTag =
            "/search?q=one&amp;duration=short&amp;podcast=Show&amp;collection=tech&amp;tag=kotlin" +
                "&amp;episodeType=full&amp;year=2022&amp;sort=oldest"
        assertTrue(linkWithoutTheFirstTag in page, "no link to $linkWithoutTheFirstTag in: $page")
    }

    @Test
    fun `the search API reads its page and page size from the query string`() {
        given()
            .get("/api/search?page=3&pageSize=7")
            .then()
            .statusCode(200)
            .body("page", equalTo(3))
            .body("pageSize", equalTo(7))
    }
}
