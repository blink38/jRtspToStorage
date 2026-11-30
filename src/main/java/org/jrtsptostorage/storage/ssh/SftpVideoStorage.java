package org.jrtsptostorage.storage.ssh;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import lombok.extern.log4j.Log4j2;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.auth.password.PasswordIdentityProvider;
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier;
import org.apache.sshd.client.keyverifier.RejectAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClient.Attributes;
import org.apache.sshd.sftp.client.SftpClient.CloseableHandle;
import org.apache.sshd.sftp.client.SftpClient.DirEntry;
import org.apache.sshd.sftp.client.SftpClient.OpenMode;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHPosixRenameExtension;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.storage.LiveCapableStorage;
import org.jrtsptostorage.storage.RemoteFile;
import org.jrtsptostorage.storage.RemotePathResolver;
import org.jrtsptostorage.storage.StorageException;

/**
 * SFTP storage (Apache MINA SSHD): private-key authentication only, strict {@code known_hosts} verification,
 * one SSH session + SFTP channel shared by all threads and re-opened when closed.
 * <p>
 * Remote layout: {@code <base-path>/<camera>/yyyy/MM/dd/<file>}. Keys given to this class are relative to
 * {@code base-path}.
 */
@Log4j2
public class SftpVideoStorage implements LiveCapableStorage {

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration AUTH_TIMEOUT = Duration.ofSeconds(15);
    /** Max wait for one SFTP response (MINA uses IDLE_TIMEOUT for it); also closes an idle session. */
    static final Duration IO_TIMEOUT = Duration.ofSeconds(60);
    static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(20);
    static final Duration REACHABILITY_TIMEOUT = Duration.ofSeconds(5);
    static final String PART_SUFFIX = ".part";
    /** Largest payload of one SSH_FXP_WRITE (OpenSSH accepts up to 256 KiB). */
    private static final int WRITE_CHUNK = 64 * 1024;

    private static final Pattern CAMERA_DIR = Pattern.compile("^[a-z0-9_-]+$");
    private static final Pattern YEAR_DIR = Pattern.compile("^\\d{4}$");
    private static final Pattern MONTH_OR_DAY_DIR = Pattern.compile("^\\d{2}$");

    private final String name;
    private final StorageConfig config;
    private final String basePath;
    private final List<KeyPair> identities;
    private final SshClient client;
    private final Object connectLock = new Object();
    private volatile Connection connection;

    private record Connection(ClientSession session, SftpClient sftp) {
        boolean isOpen() {
            return session.isOpen() && sftp.isOpen();
        }
    }

    /**
     * Loads the private key and starts the SSH client; does not connect (the first operation does).
     *
     * @throws IllegalStateException if the private key cannot be read or decrypted
     */
    public SftpVideoStorage(String name, StorageConfig config) {
        this.name = name;
        this.config = config;
        this.basePath = normalizeBasePath(config.basePath());
        this.identities = loadIdentities(config.privateKey(), config.privateKeyPassphrase());
        this.client = createClient(config.knownHosts());
        this.client.start();
    }

    private static String normalizeBasePath(String path) {
        String p = path == null || path.isBlank() ? "." : path.strip();
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static List<KeyPair> loadIdentities(Path privateKey, String passphrase) {
        FilePasswordProvider passwords = passphrase == null || passphrase.isEmpty()
                ? FilePasswordProvider.EMPTY
                : FilePasswordProvider.of(passphrase);
        try (InputStream in = Files.newInputStream(privateKey)) {
            List<KeyPair> keys = new ArrayList<>();
            Iterable<KeyPair> loaded = SecurityUtils.loadKeyPairIdentities(
                    null, NamedResource.ofName(privateKey.toString()), in, passwords);
            if (loaded != null) {
                loaded.forEach(keys::add);
            }
            if (keys.isEmpty()) {
                throw new IllegalStateException("No key found in private key file " + privateKey);
            }
            return List.copyOf(keys);
        } catch (IOException | GeneralSecurityException e) {
            // The message never contains the passphrase.
            throw new IllegalStateException("Cannot load private key " + privateKey + " (wrong passphrase or "
                    + "unsupported format?): " + e.getMessage(), e);
        }
    }

    private static SshClient createClient(Path knownHosts) {
        SshClient c = SshClient.setUpDefaultClient();
        // Strict verification: unknown or modified host key -> rejected; the file is never written.
        c.setServerKeyVerifier(new KnownHostsServerKeyVerifier(RejectAllServerKeyVerifier.INSTANCE, knownHosts));
        // Ignore ~/.ssh/config and default ~/.ssh identities; public key authentication only.
        c.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
        c.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        c.setPasswordIdentityProvider(PasswordIdentityProvider.EMPTY_PASSWORDS_PROVIDER);
        c.setUserAuthFactories(List.of(UserAuthPublicKeyFactory.INSTANCE));
        CoreModuleProperties.IO_CONNECT_TIMEOUT.set(c, CONNECT_TIMEOUT);
        CoreModuleProperties.AUTH_TIMEOUT.set(c, AUTH_TIMEOUT);
        CoreModuleProperties.IDLE_TIMEOUT.set(c, IO_TIMEOUT);
        CoreModuleProperties.NIO2_READ_TIMEOUT.set(c, IO_TIMEOUT.plusSeconds(15));
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(c, HEARTBEAT_INTERVAL);
        CoreModuleProperties.HEARTBEAT_NO_REPLY_MAX.set(c, 3);
        CoreModuleProperties.NIO_WORKERS.set(c, 2);
        return c;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public boolean liveStreamingEnabled() {
        return config.liveStreamingEnabled();
    }

    // ---------------------------------------------------------------------------------------------- upload

    @Override
    public void upload(Path localFile, String remoteKey) throws StorageException {
        String target = remotePath(remoteKey);
        String part = target + PART_SUFFIX;
        Connection conn = connect();
        try {
            long localSize = Files.size(localFile);
            writeFile(conn.sftp(), localFile, part);
            long remoteSize = conn.sftp().stat(part).getSize();
            if (remoteSize != localSize) {
                removeIfExists(conn.sftp(), part);
                throw new StorageException("Upload of " + remoteKey + " to " + name + " incomplete: remote size "
                        + remoteSize + " != local size " + localSize);
            }
            rename(conn.sftp(), part, target);
            log.debug("Uploaded {} to {}:{} ({} bytes)", localFile, name, target, localSize);
        } catch (IOException e) {
            throw failure(conn, "upload " + remoteKey, e);
        }
    }

    private void writeFile(SftpClient sftp, Path localFile, String remote) throws IOException {
        try {
            copy(sftp, localFile, remote);
        } catch (SftpException e) {
            if (e.getStatus() != SftpConstants.SSH_FX_NO_SUCH_FILE) {
                throw e;
            }
            mkdirs(sftp, parentOf(remote));
            copy(sftp, localFile, remote);
        }
    }

    private static void copy(SftpClient sftp, Path localFile, String remote) throws IOException {
        try (OutputStream out = sftp.write(remote, OpenMode.Write, OpenMode.Create, OpenMode.Truncate)) {
            Files.copy(localFile, out);
        }
    }

    /** Rename overwriting the target: posix-rename@openssh.com if offered, else remove + rename (SFTP v3). */
    private static void rename(SftpClient sftp, String from, String to) throws IOException {
        OpenSSHPosixRenameExtension posix = sftp.getExtension(OpenSSHPosixRenameExtension.class);
        if (posix != null && posix.isSupported()) {
            posix.posixRename(from, to);
        } else {
            removeIfExists(sftp, to);
            sftp.rename(from, to);
        }
    }

    // ------------------------------------------------------------------------------------------------ live

    @Override
    public void writeLive(String remoteKey, long offset, byte[] data, int length) throws StorageException {
        String path = remotePath(remoteKey) + LIVE_SUFFIX;
        Connection conn = connect();
        try (CloseableHandle handle = openForWrite(conn.sftp(), path)) {
            for (int done = 0; done < length; ) {
                int n = Math.min(WRITE_CHUNK, length - done);
                conn.sftp().write(handle, offset + done, data, done, n);
                done += n;
            }
        } catch (IOException e) {
            throw failure(conn, "live write " + remoteKey + LIVE_SUFFIX, e);
        }
    }

    private CloseableHandle openForWrite(SftpClient sftp, String path) throws IOException {
        EnumSet<OpenMode> modes = EnumSet.of(OpenMode.Write, OpenMode.Create);
        try {
            return sftp.open(path, modes);
        } catch (SftpException e) {
            if (e.getStatus() != SftpConstants.SSH_FX_NO_SUCH_FILE) {
                throw e;
            }
            mkdirs(sftp, parentOf(path));
            return sftp.open(path, modes);
        }
    }

    @Override
    public void deleteLive(String remoteKey) throws StorageException {
        Connection conn = connect();
        try {
            removeIfExists(conn.sftp(), remotePath(remoteKey) + LIVE_SUFFIX);
        } catch (IOException e) {
            throw failure(conn, "delete " + remoteKey + LIVE_SUFFIX, e);
        }
    }

    @Override
    public boolean exists(String remoteKey) throws StorageException {
        Connection conn = connect();
        try {
            return statIfExists(conn.sftp(), remotePath(remoteKey)).isPresent();
        } catch (IOException e) {
            throw failure(conn, "stat " + remoteKey, e);
        }
    }

    @Override
    public List<RemoteFile> listLive(Instant olderThan) throws StorageException {
        Connection conn = connect();
        SftpClient sftp = conn.sftp();
        List<RemoteFile> result = new ArrayList<>();
        try {
            for (DayDir day : dayDirs(sftp)) {
                for (DirEntry e : list(sftp, basePath + "/" + day.key())) {
                    Attributes a = e.getAttributes();
                    String file = e.getFilename();
                    if (!a.isRegularFile() || !file.endsWith(LIVE_SUFFIX) || a.getModifyTime() == null) {
                        continue;
                    }
                    Instant mtime = a.getModifyTime().toInstant();
                    if (mtime.isBefore(olderThan)) {
                        String key = day.key() + "/" + file.substring(0, file.length() - LIVE_SUFFIX.length());
                        result.add(new RemoteFile(key, a.getSize(), mtime));
                    }
                }
            }
            return result;
        } catch (IOException e) {
            throw failure(conn, "list live files", e);
        }
    }

    @Override
    public void downloadLive(String remoteKey, Path localFile) throws StorageException {
        Connection conn = connect();
        try (InputStream in = conn.sftp().read(remotePath(remoteKey) + LIVE_SUFFIX)) {
            Files.copy(in, localFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw failure(conn, "download " + remoteKey + LIVE_SUFFIX, e);
        }
    }

    // ------------------------------------------------------------------------------------------- retention

    @Override
    public int deleteOlderThan(LocalDate cutoff) throws StorageException {
        Connection conn = connect();
        SftpClient sftp = conn.sftp();
        int deleted = 0;
        try {
            for (String camera : subDirs(sftp, basePath, CAMERA_DIR)) {
                String cameraPath = basePath + "/" + camera;
                for (String year : subDirs(sftp, cameraPath, YEAR_DIR)) {
                    String yearPath = cameraPath + "/" + year;
                    for (String month : subDirs(sftp, yearPath, MONTH_OR_DAY_DIR)) {
                        String monthPath = yearPath + "/" + month;
                        for (String day : subDirs(sftp, monthPath, MONTH_OR_DAY_DIR)) {
                            String key = camera + "/" + year + "/" + month + "/" + day;
                            Optional<LocalDate> date = RemotePathResolver.dateOf(key);
                            if (date.isPresent() && date.get().isBefore(cutoff)) {
                                int n = deleteRecursively(sftp, monthPath + "/" + day);
                                log.debug("Retention {}: deleted {} ({} files)", name, key, n);
                                deleted += n;
                            }
                        }
                        removeIfEmpty(sftp, monthPath);
                    }
                    removeIfEmpty(sftp, yearPath);
                }
            }
            return deleted;
        } catch (IOException e) {
            throw failure(conn, "retention (" + deleted + " files deleted before the error)", e);
        }
    }

    private static int deleteRecursively(SftpClient sftp, String dir) throws IOException {
        int count = 0;
        for (DirEntry e : list(sftp, dir)) {
            String child = dir + "/" + e.getFilename();
            if (e.getAttributes().isDirectory()) {
                count += deleteRecursively(sftp, child);
            } else {
                sftp.remove(child);
                count++;
            }
        }
        sftp.rmdir(dir);
        return count;
    }

    private static void removeIfEmpty(SftpClient sftp, String dir) throws IOException {
        if (list(sftp, dir).isEmpty()) {
            try {
                sftp.rmdir(dir);
            } catch (SftpException e) {
                // A file may have been written meanwhile (live upload): keep the directory.
                log.debug("Could not remove empty directory {}: {}", dir, e.getMessage());
            }
        }
    }

    // ----------------------------------------------------------------------------------------- reachability

    @Override
    public boolean isReachable() {
        CompletableFuture<Boolean> probe = new CompletableFuture<>();
        Thread.ofVirtual().name("sftp-probe-" + name).start(() -> {
            try {
                Connection conn = connect(REACHABILITY_TIMEOUT);
                try {
                    // A missing base path still means "reachable": upload creates it.
                    Optional<Attributes> base = statIfExists(conn.sftp(), basePath);
                    probe.complete(base.isEmpty() || base.get().isDirectory());
                } catch (IOException e) {
                    throw failure(conn, "stat " + basePath, e);
                }
            } catch (Exception e) {
                log.debug("Storage {} unreachable: {}", name, e.getMessage());
                probe.complete(false);
            }
        });
        try {
            return probe.get(REACHABILITY_TIMEOUT.toMillis() * 2, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.debug("Storage {} reachability check timed out", name);
            return false;
        }
    }

    // ------------------------------------------------------------------------------------------ connection

    private Connection connect() throws StorageException {
        return connect(CONNECT_TIMEOUT);
    }

    /** Returns the shared connection, opening a new one if there is none or it was closed. */
    private Connection connect(Duration timeout) throws StorageException {
        Connection conn = connection;
        if (conn != null && conn.isOpen()) {
            return conn;
        }
        synchronized (connectLock) {
            conn = connection;
            if (conn != null && conn.isOpen()) {
                return conn;
            }
            if (conn != null) {
                closeQuietly(conn);
                connection = null;
            }
            try {
                conn = openConnection(timeout);
            } catch (IOException e) {
                throw new StorageException("Cannot connect to SFTP storage " + name + " (" + config.user() + "@"
                        + config.host() + ":" + config.port() + "): " + e.getMessage(), e);
            }
            connection = conn;
            log.info("SFTP storage {} connected to {}:{}", name, config.host(), config.port());
            return conn;
        }
    }

    private Connection openConnection(Duration timeout) throws IOException {
        ClientSession session = client.connect(config.user(), config.host(), config.port())
                .verify(timeout)
                .getClientSession();
        try {
            identities.forEach(session::addPublicKeyIdentity);
            session.auth().verify(AUTH_TIMEOUT);
            SftpClient sftp = SftpClientFactory.instance().createSftpClient(session);
            return new Connection(session, sftp);
        } catch (IOException | RuntimeException e) {
            session.close(true);
            throw e;
        }
    }

    /**
     * Wraps an I/O error. A server status error ({@link SftpException}) leaves the connection usable; any other
     * I/O error (timeout, broken channel) drops it so that the next operation reconnects.
     */
    private StorageException failure(Connection conn, String operation, IOException e) {
        if (!(e instanceof SftpException)) {
            synchronized (connectLock) {
                if (connection == conn) {
                    connection = null;
                }
            }
            closeQuietly(conn);
        }
        return new StorageException("SFTP " + operation + " on " + name + " failed: " + e.getMessage(), e);
    }

    private void closeQuietly(Connection conn) {
        try {
            conn.sftp().close();
        } catch (IOException | RuntimeException e) {
            log.debug("Error closing SFTP channel of {}: {}", name, e.getMessage());
        }
        conn.session().close(true);
    }

    @Override
    public void close() {
        synchronized (connectLock) {
            if (connection != null) {
                closeQuietly(connection);
                connection = null;
            }
        }
        client.stop();
    }

    // --------------------------------------------------------------------------------------------- helpers

    String remotePath(String remoteKey) {
        if (remoteKey.startsWith("/") || remoteKey.contains("..")) {
            throw new IllegalArgumentException("Invalid remote key " + remoteKey);
        }
        return basePath + "/" + remoteKey;
    }

    private static String parentOf(String path) {
        int i = path.lastIndexOf('/');
        return i <= 0 ? "/" : path.substring(0, i);
    }

    /** Creates {@code dir} and its missing parents; tolerates concurrent creation. */
    private static void mkdirs(SftpClient sftp, String dir) throws IOException {
        Optional<Attributes> attrs = statIfExists(sftp, dir);
        if (attrs.isPresent()) {
            if (!attrs.get().isDirectory()) {
                throw new IOException(dir + " exists and is not a directory");
            }
            return;
        }
        String parent = parentOf(dir);
        if (!parent.equals(dir) && !parent.equals("/") && !parent.equals(".")) {
            mkdirs(sftp, parent);
        }
        try {
            sftp.mkdir(dir);
        } catch (SftpException e) {
            Optional<Attributes> now = statIfExists(sftp, dir);
            if (now.isEmpty() || !now.get().isDirectory()) {
                throw e;
            }
        }
    }

    private static Optional<Attributes> statIfExists(SftpClient sftp, String path) throws IOException {
        try {
            return Optional.of(sftp.stat(path));
        } catch (SftpException e) {
            if (e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private static void removeIfExists(SftpClient sftp, String path) throws IOException {
        try {
            sftp.remove(path);
        } catch (SftpException e) {
            if (e.getStatus() != SftpConstants.SSH_FX_NO_SUCH_FILE) {
                throw e;
            }
        }
    }

    /** Directory entries without {@code .} and {@code ..}; empty if the directory does not exist. */
    private static List<DirEntry> list(SftpClient sftp, String dir) throws IOException {
        List<DirEntry> entries = new ArrayList<>();
        try {
            for (DirEntry e : sftp.readDir(dir)) {
                if (!".".equals(e.getFilename()) && !"..".equals(e.getFilename())) {
                    entries.add(e);
                }
            }
        } catch (SftpException e) {
            if (e.getStatus() != SftpConstants.SSH_FX_NO_SUCH_FILE) {
                throw e;
            }
        } catch (RuntimeException e) {
            // MINA reports errors raised while iterating (e.g. directory deleted concurrently by retention)
            // as an unchecked wrapper: a vanished directory is simply empty
            if (e.getCause() instanceof SftpException se && se.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) {
                return List.of();
            }
            throw e;
        }
        return entries;
    }

    private static List<String> subDirs(SftpClient sftp, String dir, Pattern namePattern) throws IOException {
        return list(sftp, dir).stream()
                .filter(e -> e.getAttributes().isDirectory() && namePattern.matcher(e.getFilename()).matches())
                .map(DirEntry::getFilename)
                .sorted()
                .toList();
    }

    private record DayDir(String key, LocalDate date) {
    }

    /** Every {@code <camera>/yyyy/MM/dd} directory matching the layout (relative keys). */
    private List<DayDir> dayDirs(SftpClient sftp) throws IOException {
        List<DayDir> days = new ArrayList<>();
        for (String camera : subDirs(sftp, basePath, CAMERA_DIR)) {
            for (String year : subDirs(sftp, basePath + "/" + camera, YEAR_DIR)) {
                String yearKey = camera + "/" + year;
                for (String month : subDirs(sftp, basePath + "/" + yearKey, MONTH_OR_DAY_DIR)) {
                    String monthKey = yearKey + "/" + month;
                    for (String day : subDirs(sftp, basePath + "/" + monthKey, MONTH_OR_DAY_DIR)) {
                        String key = monthKey + "/" + day;
                        RemotePathResolver.dateOf(key).ifPresent(d -> days.add(new DayDir(key, d)));
                    }
                }
            }
        }
        return days;
    }

    @Override
    public String toString() {
        return "SftpVideoStorage[" + name + ", " + config.user() + "@" + config.host() + ":" + config.port()
                + basePath + "]";
    }
}
