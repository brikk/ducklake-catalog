package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** 0.19 contract: Java is preferred, native URLs are explicit, native opt-in READ_ONLY is unsupported. */
internal class TestQuackTransportPolicy {
    @Test
    fun javaQuackIsThePreferredSupportedRemoteReader() {
        assertThat(Spec11ReadRoute.forUrl("jdbc:quack://unused.invalid:1"))
            .isEqualTo(Spec11ReadRoute.JAVA_QUACK)
        assertThat(QuackBackedDuckDbCatalogUrl.matches("jdbc:quack://unused.invalid:1")).isFalse()
    }

    @Test
    fun nativeOptInReaderFailsWithAnActionableDomainErrorBeforePoolOrNetworkInitialization() {
        for (format in listOf(null, DucklakeCatalogFormat.V1_0, DucklakeCatalogFormat.V1_1)) {
            val config = DucklakeCatalogConfig().apply {
                catalogDatabaseUrl = "jdbc:duckdb:quack://must-not-connect.invalid:1?metadata_catalog=meta"
                catalogDatabasePassword = "not-a-real-secret"
                enableFinal11Reads = true
                requiredCatalogFormat = format
            }
            assertThatThrownBy { JdbcDucklakeCatalog(config) }
                .isExactlyInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("READ_ONLY")
                .hasMessageContaining("jdbc:quack://")
                .hasMessageContaining("enableFinal11Reads=false")
                .hasMessageNotContaining("not-a-real-secret")
                .hasMessageNotContaining("must-not-connect")
        }
    }

    @Test
    fun nativeLegacyWriterRemainsExplicitAndDoesNotBecomeAJavaOr11Connection() {
        val native = QuackBackedDuckDbCatalogUrl.parse(
            "jdbc:duckdb:quack://unused.invalid:1?metadata_catalog=meta", "test-token", "/data",
        )
        assertThat(native.connectionInitSql())
            .contains("ATTACH 'ducklake:quack:unused.invalid:1'")
            .contains("DUCKLAKE_VERSION '1.0', AUTOMATIC_MIGRATION FALSE")
        assertThat(QuackBackedDuckDbCatalogUrl.matches("jdbc:duckdb:quack://unused.invalid:1")).isTrue()
    }
}
