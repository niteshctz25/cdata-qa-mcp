package db;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.sql.*;
import java.util.Properties;
import java.util.logging.Logger;

public class DriverShimLoader {

    private Connection connection;

    public static class RuntimeDriverShim implements Driver {
        private final Driver driver;

        public RuntimeDriverShim(Driver d) {
            this.driver = d;
        }

        @Override
        public boolean acceptsURL(String u) throws SQLException {
            return this.driver.acceptsURL(u);
        }

        @Override
        public Connection connect(String u, Properties p) throws SQLException {
            return this.driver.connect(u, p);
        }

        @Override
        public int getMajorVersion() {
            return this.driver.getMajorVersion();
        }

        @Override
        public int getMinorVersion() {
            return this.driver.getMinorVersion();
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String u, Properties p) throws SQLException {
            return this.driver.getPropertyInfo(u, p);
        }

        @Override
        public boolean jdbcCompliant() {
            return this.driver.jdbcCompliant();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }

    public void loadDriver(String jarPath, String driverClassName) throws Exception {
        File jarFile = new File(jarPath);
        if (!jarFile.exists()) {
            throw new Exception("JAR file not found: " + jarPath);
        }
        URL url = jarFile.toURI().toURL();
        URLClassLoader ucl = new URLClassLoader(new URL[]{url}, this.getClass().getClassLoader());
        Driver driver = (Driver) Class.forName(driverClassName, true, ucl).getDeclaredConstructor().newInstance();
        DriverManager.registerDriver(new RuntimeDriverShim(driver));
    }

    public Connection connect(String connectionString) throws SQLException {
        this.connection = DriverManager.getConnection(connectionString);
        return this.connection;
    }

    public void disconnect() {
        if (connection != null) {
            try { connection.close(); } catch (Exception ignored) {}
        }
    }

    public Connection getConnection() { return connection; }
}

