// e2e-24 #220 (T-14-127, unit r32-export): a TCP forwarder that r32/export.py starts inside the Jenkins container
// (docker cp, then `java /tmp/Forward.java <port> <host> <port>`), so a MySQL / MariaDB target can reach the MySQL
// server through a loopback address of the controller (127.0.0.1:<port>). The bytes pass unchanged, TLS included.
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

public class Forward {
    public static void main(String[] args) throws Exception {
        int listen = Integer.parseInt(args[0]);
        String host = args[1];
        int port = Integer.parseInt(args[2]);
        try (ServerSocket server = new ServerSocket(listen, 50, InetAddress.getLoopbackAddress())) {
            System.out.println("forwarding 127.0.0.1:" + listen + " to " + host + ":" + port);
            while (true) {
                Socket in = server.accept();
                Socket out = new Socket(host, port);
                pipe(in, out);
                pipe(out, in);
            }
        }
    }

    private static void pipe(Socket from, Socket to) {
        Thread t = new Thread(() -> {
            try (InputStream i = from.getInputStream(); OutputStream o = to.getOutputStream()) {
                byte[] b = new byte[16384];
                for (int n; (n = i.read(b)) >= 0; ) {
                    o.write(b, 0, n);
                    o.flush();
                }
            } catch (Exception e) {
                // the other side closed
            } finally {
                try { from.close(); } catch (Exception e) { }
                try { to.close(); } catch (Exception e) { }
            }
        });
        t.setDaemon(true);
        t.start();
    }
}
