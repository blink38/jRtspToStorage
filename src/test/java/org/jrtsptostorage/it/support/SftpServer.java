package org.jrtsptostorage.it.support;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import static org.awaitility.Awaitility.await;

/**
 * {@code atmoz/sftp} server with an ed25519 client key generated at test time and a {@code known_hosts} built from
 * the container's host keys ({@code [host]:port} entries). The host port is fixed for the container's lifetime so
 * that the server can be stopped and started again (storage outage) without the daemon's configuration changing.
 *
 * <p>Remote keys used by the helpers are relative to the daemon's base path {@link #BASE_PATH}.
 */
public final class SftpServer implements AutoCloseable {

    public static final String IMAGE = "atmoz/sftp:latest";
    public static final String USER = "jrtsp";
    public static final int UID = 1001;
    /** Base path seen by the SFTP client (chrooted in /home/jrtsp). */
    public static final String BASE_PATH = "/upload";
    private static final String CONTAINER_BASE = "/home/" + USER + BASE_PATH;

    private static SftpServer shared;

    private final GenericContainer<?> container;
    private final int port;
    private final Path privateKey;
    private final Path knownHosts;
    private final Path workDir;

    /** Container whose SSH port is published on a fixed host port. */
    private static final class Container extends GenericContainer<Container> {
        Container(int hostPort) {
            super(DockerImageName.parse(IMAGE));
            addFixedExposedPort(hostPort, 22);
        }
    }

    private SftpServer(Path workDir) {
        this.workDir = workDir;
        this.port = freePort();
        this.privateKey = Tools.generateEd25519Key(workDir, "id_ed25519");
        Container c = new Container(port)
                .withCommand(USER + "::" + UID + ":" + UID + ":upload")
                .withCopyFileToContainer(MountableFile.forHostPath(privateKey.resolveSibling("id_ed25519.pub")),
                        "/home/" + USER + "/.ssh/keys/id_ed25519.pub")
                .waitingFor(Wait.forLogMessage(".*Server listening on 0\\.0\\.0\\.0 port 22.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(60)));
        c.start();
        this.container = c;
        this.knownHosts = workDir.resolve("known_hosts");
        writeKnownHosts(knownHosts, hostKeys());
    }

    /** Shared server (one per test JVM), never stopped by the tests. */
    public static synchronized SftpServer shared() {
        if (shared == null) {
            shared = new SftpServer(LocalDirs.workRoot().resolve("sftp-shared"));
        }
        return shared;
    }

    /** Dedicated server, e.g. for tests that stop it. */
    public static SftpServer startNew(String name) {
        return new SftpServer(LocalDirs.workRoot().resolve("sftp-" + name + "-" + System.nanoTime()));
    }

    public String host() {
        return container.getHost();
    }

    public int port() {
        return port;
    }

    public Path privateKey() {
        return privateKey;
    }

    public Path knownHosts() {
        return knownHosts;
    }

    /** A known_hosts file listing an unrelated ed25519 key for this server (MITM / reinstalled host). */
    public Path wrongKnownHosts() {
        try {
            Path other = Tools.generateEd25519Key(workDir.resolve("other"), "other_host_key");
            String pub = Files.readString(other.resolveSibling("other_host_key.pub")).strip();
            Path file = workDir.resolve("known_hosts.wrong");
            writeKnownHosts(file, List.of(pub));
            return file;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Public host keys of the server ({@code type base64 comment}). */
    private List<String> hostKeys() {
        String out = exec("sh", "-c", "cat /etc/ssh/ssh_host_*_key.pub");
        return Arrays.stream(out.split("\n")).map(String::strip).filter(l -> !l.isEmpty()).toList();
    }

    private void writeKnownHosts(Path file, List<String> keys) {
        String hosts = "[" + host() + "]:" + port + (host().equals("localhost") ? ",[127.0.0.1]:" + port : "");
        String content = keys.stream()
                .map(k -> {
                    String[] f = k.split("\\s+");
                    return hosts + " " + f[0] + " " + f[1];
                })
                .collect(Collectors.joining("\n", "", "\n"));
        try {
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ remote files

    /** Every regular file under the base path, as keys relative to it, sorted. */
    public List<String> listFiles() {
        return listUnderBase("f");
    }

    /** Every directory under the base path (base excluded), as keys relative to it, sorted. */
    public List<String> listDirectories() {
        return listUnderBase("d");
    }

    private List<String> listUnderBase(String type) {
        String out = exec("sh", "-c", "cd " + CONTAINER_BASE + " && find . -mindepth 1 -type " + type);
        return Arrays.stream(out.split("\n"))
                .map(String::strip)
                .filter(l -> l.startsWith("./"))
                .map(l -> l.substring(2))
                .sorted()
                .toList();
    }

    public boolean exists(String key) {
        return execResult("test", "-e", CONTAINER_BASE + "/" + key).getExitCode() == 0;
    }

    public void download(String key, Path local) {
        try {
            Files.createDirectories(local.getParent());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        container.copyFileFromContainer(CONTAINER_BASE + "/" + key, local.toString());
    }

    /** Puts a file at {@code key} (owned by the SFTP user) with the given modification time. */
    public void put(Path local, String key, Instant mtime) {
        String remote = CONTAINER_BASE + "/" + key;
        String dir = remote.substring(0, remote.lastIndexOf('/'));
        exec("mkdir", "-p", dir);
        container.copyFileToContainer(MountableFile.forHostPath(local), remote);
        exec("chown", "-R", UID + ":" + UID, CONTAINER_BASE);
        exec("touch", "-d", "@" + mtime.getEpochSecond(), remote);
    }

    /** Creates directory {@code key} (and parents) owned by the SFTP user. */
    public void mkdirs(String key) {
        exec("mkdir", "-p", CONTAINER_BASE + "/" + key);
        exec("chown", "-R", UID + ":" + UID, CONTAINER_BASE);
    }

    // ------------------------------------------------------------------ outage

    /** Stops the container (connections refused) but keeps it, its files, host keys and port. */
    public void stop() {
        DockerClientFactory.instance().client().stopContainerCmd(container.getContainerId()).withTimeout(2).exec();
    }

    /** Starts the stopped container again and waits for the SSH banner. */
    public void start() {
        DockerClientFactory.instance().client().startContainerCmd(container.getContainerId()).exec();
        await("SSH banner on port " + port).atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500))
                .ignoreExceptions()
                .until(this::bannerReceived);
    }

    private boolean bannerReceived() throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host(), port), 2_000);
            s.setSoTimeout(2_000);
            InputStream in = s.getInputStream();
            byte[] buf = new byte[8];
            int n = in.readNBytes(buf, 0, buf.length);
            return new String(buf, 0, n, StandardCharsets.US_ASCII).startsWith("SSH-");
        }
    }

    @Override
    public void close() {
        container.stop();
    }

    // ------------------------------------------------------------------ helpers

    private String exec(String... command) {
        ExecResult r = execResult(command);
        if (r.getExitCode() != 0) {
            throw new IllegalStateException("Command " + String.join(" ", command) + " failed in SFTP container: "
                    + r.getStderr());
        }
        return r.getStdout();
    }

    private ExecResult execResult(String... command) {
        try {
            return container.execInContainer(command);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            s.setReuseAddress(true);
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
