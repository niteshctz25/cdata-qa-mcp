import server.AppServer;

import java.awt.Desktop;
import java.net.URI;

public class Main {
    public static void main(String[] args) throws Exception {
        int port = AppServer.findFreePort(5000);
        AppServer server = new AppServer(port);
        server.start();

        String url = "http://localhost:" + port;
        System.out.println("CData Query Generation and Validation running at: " + url);

        try {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(new URI(url));
            }
        } catch (Exception e) {
            System.out.println("Open in browser: " + url);
        }

        Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
        Thread.currentThread().join();
    }
}
