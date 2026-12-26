// Optional JVM interop test: use the unmodified Kakushi Android debug
// classes. Test identities are disposable; no Android device is required.
package app.yoshisumi.kakushi;

import java.io.*;
import java.net.*;
import java.security.*;
import java.security.cert.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Objects;
import kotlin.Unit;
import kotlin.coroutines.*;
import org.json.JSONObject;

public final class AndroidPeer {
    private static final Continuation<Object> immediate = new Continuation<>() {
        public CoroutineContext getContext() { return EmptyCoroutineContext.INSTANCE; }
        public void resumeWith(Object result) { throw new AssertionError("unexpected suspension"); }
    };

    static final class Channel implements AutoCloseable {
        final Socket socket;
        final DeviceChannel tls;
        Channel(DeviceIdentity self, PairTarget target) throws Exception {
            socket = new Socket("192.168.56.1", 42570);
            socket.setSoTimeout(15000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            if (target.getEndpoint().getWebSocket()) {
                // The reverse proxy terminates outer HTTPS; exercise its
                // WebSocket upstream, including the end-to-end inner TLS.
                DeviceWebSocket tunnel = DeviceWebSocket.Companion.client(in, out, "example.org", "/pair");
                in = tunnel.getInput();
                out = tunnel.getOutput();
            }
            tls = self.secure(in, out, false, target.getPin()::equals);
        }
        public void close() throws IOException { socket.close(); }
    }

    static void require(boolean ok) {
        if (!ok) throw new AssertionError("Android compatibility");
    }

    static void control(DeviceIdentity self, String link) throws Exception {
        PairTarget target = Objects.requireNonNull(PairTarget.Companion.parse(link));
        try (var c = new Channel(self, target)) {
            Object r = PairProtocolKt.requestPairing(c.tls, target, "Android JVM", p -> {
                require(p.getPin().equals(target.getPin()));
                return Unit.INSTANCE;
            }, immediate);
            require(r == Unit.INSTANCE);
        }
        try (var c = new Channel(self, target)) {
            var out = new DataOutputStream(c.tls.getOutput());
            out.writeInt(DeviceLinkKt.USE_DEVICE);
            PairProtocolKt.deviceFrame(out, new JSONObject().put("op","status"), PairProtocolKt.DEVICE_FRAME);
            JSONObject reply = PairProtocolKt.deviceFrame(new DataInputStream(c.tls.getInput()), PairProtocolKt.DEVICE_FRAME);
            require(reply.getBoolean("ok") && new DeviceControlStatus(reply).getManagement());
        }
        try (var c = new Channel(self, target)) {
            JSONObject list = (JSONObject) RemoteTransportKt.requestRemote(c.tls, "profiles.list", new JSONObject(),
                    null, null, () -> true, immediate);
            require(list.getInt("total") >= 0 && list.getString("view").length() == 64);
        }
    }

    static void receive(DeviceIdentity self, String expected, DataOutputStream pipe) throws Exception {
        var local = PairAddress.Companion.local("192.168.56.2", 42571);
        var target = PairTarget.Companion.issue(local, self.getPin());
        try (var server = new ServerSocket(42571, 4, InetAddress.getByName(local.getHost()))) {
            server.setSoTimeout(15000);
            pipe.writeUTF(target.link());
            pipe.flush();
            try (var socket = server.accept()) {
                socket.setSoTimeout(12000);
                var channel = self.secure(socket.getInputStream(), socket.getOutputStream(), true, expected::equals);
                var in = new DataInputStream(channel.getInput());
                require(in.readInt() == DeviceLinkKt.JOIN_DEVICE && in.readUTF().equals(target.getCode())
                        && in.readUTF().equals(target.getNonce()) && !in.readUTF().isEmpty());
                require(PairProtocolKt.confirmPairing(channel, true, "Android JVM", k -> Unit.INSTANCE, immediate) == Unit.INSTANCE);
            }
            try (var socket = server.accept()) {
                socket.setSoTimeout(12000);
                var channel = self.secure(socket.getInputStream(), socket.getOutputStream(), true, expected::equals);
                var in = new DataInputStream(channel.getInput());
                require(in.readInt() == DeviceLinkKt.USE_DEVICE);
                var req = PairProtocolKt.deviceFrame(in, PairProtocolKt.DEVICE_FRAME);
                require(req.getString("op").equals("status"));
                PairProtocolKt.deviceFrame(new DataOutputStream(channel.getOutput()),
                        new JSONObject().put("ok",true).put("phase","idle"), PairProtocolKt.DEVICE_FRAME);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (System.console() != null) throw new IOException("test pipe required");
        var input = new DataInputStream(System.in);
        var cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(
                new ByteArrayInputStream(input.readNBytes(input.readInt())));
        var key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(input.readNBytes(input.readInt())));
        var self = new DeviceIdentity(key, cert);
        if (args[0].equals("join")) control(self, input.readUTF());
        else receive(self, input.readUTF(), new DataOutputStream(System.out));
    }
}
