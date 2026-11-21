import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Objects;

/** Strict public-API witness: one query per case, native CAST ground truth, no private JNI or fallback. */
public final class JdbcTime24PublicProbe {
    public static void main(String[] args) throws Exception {
        String[] expressions = {
            "TIME '24:00:00'", "TIME_NS '24:00:00'", "TIME WITH TIME ZONE '24:00:00+00'",
            "[TIME '24:00:00',NULL]", "{'t': TIME '24:00:00'}", "row(TIME '24:00:00',NULL)",
            "TIME '23:59:59.999999'", "TIME_NS '23:59:59.999999999'", "NULL::TIME",
            "'24:00:00'::VARCHAR"
        };
        int failures = 0;
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:")) {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("PRAGMA version")) {
                if (!rows.next()) throw new AssertionError("missing runtime provenance");
                System.out.println("CORE " + rows.getString(1) + " " + rows.getString(2));
            }
            for (String expression : expressions) {
                try (Statement statement = connection.createStatement();
                     ResultSet rows = statement.executeQuery(
                         "SELECT " + expression + ",CAST(" + expression + " AS VARCHAR)")) {
                    if (!rows.next()) throw new AssertionError("missing fixture row");
                    String expected = rows.getString(2);
                    String actual = rows.getString(1);
                    if (!Objects.equals(expected, actual) || rows.wasNull() != (expected == null)) {
                        throw new AssertionError("expected " + expected + ", got " + actual);
                    }
                    if (rows.next()) throw new AssertionError("extra fixture row");
                    System.out.println("PASS " + expression);
                } catch (Exception | AssertionError error) {
                    failures++;
                    System.out.println("FAIL " + expression + ": " + error);
                }
            }
        }
        if (failures != 0) {
            throw new AssertionError(failures + "/" + expressions.length + " public getString cases failed");
        }
    }
}
