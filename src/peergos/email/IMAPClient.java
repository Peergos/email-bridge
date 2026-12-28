package peergos.email;

import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;

import jakarta.mail.*;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.Properties;
import java.util.function.Function;

public class IMAPClient {

    private final String host;
    private final int port;

    public IMAPClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    /**
     * @param keepRemoteState if present, messages are left on the server and the last imported UID is recorded in
     *                        this file; otherwise imported messages are deleted from the server
     */
    public void retrieveEmails(String username, String password, Optional<Path> keepRemoteState,
                               Function<MimeMessage, Boolean> uploadFunc) throws MessagingException{
        boolean keepRemote = keepRemoteState.isPresent();
        Properties props = new Properties();
        props.put("mail.imaps.host", host);
        props.put("mail.imaps.port", port);
        props.put("mail.store.protocol", "imaps");
        props.put("mail.imaps.timeout", "10000");
        props.put("mail.imaps.ssl.protocols", "TLSv1.2");

        Session session = Session.getInstance(props);
        IMAPStore storeTry = null;
        IMAPFolder folderTry = null;
        try {
            IMAPStore store = (IMAPStore) session.getStore("imaps");
            storeTry = store;
            store.connect(username, password);
            if (!store.hasCapability("IDLE")) {
                throw new MessagingException("Unable to connect to server for user: " + username);
            }
            IMAPFolder folder = findInbox(store);
            if (folder.exists() && !folder.isOpen() && (folder.getType() & Folder.HOLDS_MESSAGES) != 0) {
                folder.open(keepRemote ? Folder.READ_ONLY : Folder.READ_WRITE);
            }
            if (!folder.isOpen()) {
                throw new MessagingException("Unable to open folder: " + folder.getFullName() + " for user: " + username);
            }
            folderTry = folder;
            if (keepRemote) {
                retrieveNewEmails(folder, keepRemoteState.get(), uploadFunc);
            } else {
                Message messages[] = folder.getMessages();
                for (Message message : messages) {
                    if (uploadFunc.apply((MimeMessage) message)) {
                        try {
                            message.setFlag(Flags.Flag.DELETED, true);
                        } catch (MessagingException me) {
                            //nothing much i can do
                        }
                    }
                }
            }
            close(store, folder, !keepRemote);
        } catch (Exception e) {
            e.printStackTrace();
            close(storeTry, folderTry, !keepRemote);
            throw new MessagingException("Unable to retrieve emails for user: " + username);
        }
    }
    private static void retrieveNewEmails(IMAPFolder folder, Path stateFile,
                                          Function<MimeMessage, Boolean> uploadFunc) throws MessagingException, IOException {
        long uidValidity = folder.getUIDValidity();
        long lastUid = readLastUid(stateFile, uidValidity);
        for (Message message : folder.getMessagesByUID(lastUid + 1, UIDFolder.MAXUID)) {
            long uid = folder.getUID(message);
            if (uid <= lastUid)
                continue; // a UID range n:* always includes the newest message, even if its UID is below n
            // stop at the first failure so it is retried next time rather than skipped
            if (! uploadFunc.apply((MimeMessage) message))
                return;
            writeLastUid(stateFile, uidValidity, uid);
            lastUid = uid;
        }
    }

    private static long readLastUid(Path stateFile, long uidValidity) throws IOException {
        if (! Files.exists(stateFile))
            return 0;
        Properties state = new Properties();
        try (Reader r = Files.newBufferedReader(stateFile)) {
            state.load(r);
        }
        if (Long.parseLong(state.getProperty("uidValidity")) != uidValidity) {
            System.err.println("UIDVALIDITY changed for " + stateFile + ", re-importing all emails");
            return 0;
        }
        return Long.parseLong(state.getProperty("lastUid"));
    }

    private static void writeLastUid(Path stateFile, long uidValidity, long lastUid) throws IOException {
        Files.createDirectories(stateFile.getParent());
        Properties state = new Properties();
        state.setProperty("uidValidity", Long.toString(uidValidity));
        state.setProperty("lastUid", Long.toString(lastUid));
        Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
        try (Writer w = Files.newBufferedWriter(tmp)) {
            state.store(w, null);
        }
        Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // RFC 3501 makes INBOX case-insensitive, but not all servers comply
    private static IMAPFolder findInbox(IMAPStore store) throws MessagingException {
        IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
        if (inbox.exists())
            return inbox;
        for (Folder f : store.getDefaultFolder().list("%")) {
            if (f.getName().equalsIgnoreCase("INBOX"))
                return (IMAPFolder) f;
        }
        return inbox;
    }

    private void close(Store store, Folder folder, boolean expunge) {
        try {
            if (folder != null && folder.isOpen()) {
                folder.close(expunge);
            }
            if (store != null && store.isConnected()) {
                store.close();
            }
        } catch (Exception e) {
            System.currentTimeMillis();
        }
    }
}
