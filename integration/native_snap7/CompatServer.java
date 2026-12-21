// The server emulator for integration/snap7_compat.py: prints "PORT n" and serves on 127.0.0.1 until standard input
// closes, with the areas the native Snap7 client checks. Run as a source file with target/classes on the class path.
import io.github.gijzelaerr.s7.Area;
import io.github.gijzelaerr.s7.Server;

public final class CompatServer {
    public static void main(String[] args) throws Exception {
        try (Server server = new Server()) {
            byte[] db1 = new byte[2048];
            for (int i = 0; i < db1.length; i++) {
                db1[i] = (byte) i;
            }
            server.registerArea(Area.DB, 1, db1);
            server.registerArea(Area.DB, 2, new byte[64]);
            server.registerArea(Area.DB, 3, new byte[16]);
            server.registerArea(Area.PE, 0, new byte[64]);
            server.registerArea(Area.PA, 0, new byte[64]);
            server.registerArea(Area.MK, 0, new byte[256]);
            server.registerArea(Area.TM, 0, new byte[128]);
            server.registerArea(Area.CT, 0, new byte[128]);
            int port = server.start("127.0.0.1", 0);
            System.out.println("PORT " + port);
            System.out.flush();
            System.in.transferTo(java.io.OutputStream.nullOutputStream());
        }
    }
}
