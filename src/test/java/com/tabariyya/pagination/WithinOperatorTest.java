package com.tabariyya.pagination;

import com.querydsl.core.types.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WithinOperatorTest {

    private final QueryBuilderService queryBuilderService = new QueryBuilderService();

    @Test
    void within_buildsDistanceCallWithTheCentreAndRadiusInMetres() {
        Predicate predicate = queryBuilderService.buildFilter(
                TestUser.class, "{\"coordinates\":{\"$within\":[41.01,28.97,10]}}");

        assertThat(predicate.toString())
                .contains("st_dwithin")
                .contains("coordinates")
                .contains("SRID=4326;POINT(28.97 41.01)")
                .contains("10000.0");
    }

    @Test
    void within_insideOr_buildsOneCallPerCircle() {
        Predicate predicate = queryBuilderService.buildFilter(
                TestUser.class,
                "{\"$or\":[{\"coordinates\":{\"$within\":[41.01,28.97,10]}},"
                        + "{\"coordinates\":{\"$within\":[39.92,32.85,5]}}]}");

        assertThat(predicate.toString().split("st_dwithin", -1)).hasSize(3);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "\"41.01\"                 | $within requires [latitude, longitude, radiusKm] for field: coordinates",
                "[41.01,28.97]             | $within requires [latitude, longitude, radiusKm] for field: coordinates",
                "[41.01,28.97,10,1]        | $within requires [latitude, longitude, radiusKm] for field: coordinates",
                "[41.01,\"28.97\",10]      | $within requires [latitude, longitude, radiusKm] for field: coordinates",
                "[90.1,28.97,10]           | $within requires a latitude between -90 and 90 for field: coordinates",
                "[41.01,-180.1,10]         | $within requires a longitude between -180 and 180 for field: coordinates",
                "[41.01,28.97,0]           | $within requires a positive radiusKm for field: coordinates"
            })
    void within_withInvalidCircle_isRejected(String circle, String message) {
        assertThatThrownBy(() -> queryBuilderService.buildFilter(
                        TestUser.class, "{\"coordinates\":{\"$within\":" + circle + "}}"))
                .isInstanceOf(GenericQueryDslException.class)
                .hasRootCauseMessage(message);
    }

    @SuppressWarnings("unused")
    private static class TestUser {
        private UUID id;
        private Object coordinates;
    }
}
