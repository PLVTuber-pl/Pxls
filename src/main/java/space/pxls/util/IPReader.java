package space.pxls.util;

import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.AttachmentKey;
import io.undertow.util.HeaderValues;
import space.pxls.App;

import java.net.InetAddress;
import java.util.List;

public class IPReader implements HttpHandler {
    public static AttachmentKey<String> IP = AttachmentKey.create(String.class);

    private HttpHandler next;

    public IPReader(HttpHandler next) {
        this.next = next;
    }


    @Override
    public void handleRequest(HttpServerExchange exchange) throws Exception {
        String addr = exchange.getSourceAddress().getAddress().getHostAddress();

        List<String> locals = App.getConfig().getStringList("server.proxy.localhosts");
        boolean fromProxy = isTrustedProxy(exchange.getSourceAddress().getAddress(), locals);
        for (String headerName : App.getConfig().getStringList("server.proxy.headers")) {
            if (fromProxy) {
                HeaderValues header = exchange.getRequestHeaders().get(headerName);
                if (header != null && !header.isEmpty()) {
                    addr = header.element();
                }
            }
        }

        exchange.putAttachment(IP, addr);
        next.handleRequest(exchange);
    }

    /** Entries are exact addresses or CIDR ranges (e.g. 172.16.0.0/12 for docker networks). */
    static boolean isTrustedProxy(InetAddress source, List<String> locals) {
        String addr = source.getHostAddress();
        byte[] src = source.getAddress();
        for (String entry : locals) {
            int slash = entry.indexOf('/');
            if (slash < 0) {
                if (entry.equals(addr)) return true;
                continue;
            }
            try {
                byte[] net = InetAddress.getByName(entry.substring(0, slash)).getAddress();
                int bits = Integer.parseInt(entry.substring(slash + 1));
                if (net.length != src.length || bits < 0 || bits > net.length * 8) continue;
                boolean match = true;
                for (int i = 0; i < bits && match; i++) {
                    int mask = 0x80 >> (i % 8);
                    match = (net[i / 8] & mask) == (src[i / 8] & mask);
                }
                if (match) return true;
            } catch (Exception e) {
                // Malformed entry: ignore it rather than trusting anything.
            }
        }
        return false;
    }
}
