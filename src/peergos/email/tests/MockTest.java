package peergos.email.tests;

import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import org.peergos.util.Pair;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.email.EmailBuilder;
import peergos.email.*;
import peergos.server.Builder;
import peergos.server.Main;
import peergos.server.util.Args;
import peergos.server.util.Logging;
import peergos.shared.Crypto;
import peergos.shared.NetworkAccess;
import peergos.shared.email.Attachment;
import peergos.shared.login.mfa.*;
import peergos.shared.email.EmailClient;
import peergos.shared.email.EmailMessage;
import peergos.shared.user.*;
import peergos.shared.user.fs.SecretLink;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

public class MockTest {

    private static Args args = buildArgs().with("useIPFS", "false").with("enable-gc", "false");
    private static Random random = new Random();
    private static final Crypto crypto = Main.initCrypto();
    private NetworkAccess network = null;
    private UserContext emailBridgeContext = null;
    private static final String emailBridgeUsername = "bridge";
    private static final String emailBridgePassword = "notagoodone";
    private static final String url = "http://localhost:" + args.getArg("port");
    private static final boolean isPublicServer = false;

    public MockTest() throws Exception{
        network = Builder.buildJavaNetworkAccess(new URL(url), isPublicServer, Optional.empty(), Optional.empty()).get();
        emailBridgeContext = ensureSignedUp(emailBridgeUsername, emailBridgePassword, network, crypto);
    }

    @BeforeClass
    public static void init() {
        Main.PKI_INIT.main(args);
    }

    public abstract class MockSMTPMailer extends SMTPMailer {
        public MockSMTPMailer() {
            super("", 0);
        }
        @Override
        public abstract boolean mail(Email email, String smtpUsername, String smtpPassword);
    }

    public abstract class MockIMAPClient extends IMAPClient {
        public MockIMAPClient() {
            super("", 0);
        }
        public abstract void retrieveEmails(String username, String password, Optional<Path> keepRemoteState,
                                            Function<MimeMessage, Boolean> uploadFunc) throws MessagingException;
    }

    private Pair<UserContext, SecretLink> createNewEmailUser() {
        String password = "notagoodone";
        UserContext userContext = ensureSignedUp("a-" + generateUsername(), password,
                network, crypto);

        App emailApp = App.init(userContext, "email").join();
        EmailClient client = EmailClient.load(emailApp, crypto).join();
        SecretLink secretLink = client.connectToBridge(userContext).join();
        return new Pair<>(userContext, secretLink);
    }

    protected String generateUsername() {
        return "test" + Math.abs(random.nextInt() % 1_000_000);
    }

    private void createEmail(UserContext userContext, List<String> to, List<String> cc, List<String> bcc, String subject,
                           String content, List<Attachment> attachments) {

        EmailMessage email = new EmailMessage("id", "data.id", userContext.username, subject,
                LocalDateTime.now(), to, cc, bcc,
                content, true, true, attachments, null,
                Optional.empty(), Optional.empty(), Optional.empty());

        App emailApp = App.init(userContext, "email").join();
        EmailClient client = EmailClient.load(emailApp, crypto).join();
        boolean sentEmail = client.send(email).join();
        Assert.assertTrue("email sent", sentEmail);
    }

    private Attachment createAttachment(UserContext userContext, RawAttachment rawAttachment) {
        App emailApp = App.init(userContext, "email").join();
        EmailClient client = EmailClient.load(emailApp, crypto).join();

        String uuid = client.uploadAttachment(rawAttachment.data).join();
        return new Attachment(rawAttachment.filename, rawAttachment.data.length, rawAttachment.type, uuid);
    }

    @Test
    public void sendTest() {
        Pair<UserContext, SecretLink> newUser = createNewEmailUser();
        UserContext userContext = newUser.left;
        String attachmentContent = "hello!";
        byte[] attachmentData = attachmentContent.getBytes();
        RawAttachment rawAttachment = new RawAttachment("filename.txt", attachmentData.length,
                "text/plain", attachmentData);

        Attachment attachment = createAttachment(userContext, rawAttachment);
        createEmail(userContext, Arrays.asList("a@example.com"), Collections.emptyList(), Collections.emptyList(), "subject",
                "content", Arrays.asList(attachment));
        List<Boolean> sentEmail = new ArrayList<>();
        EmailSender sender = new EmailSender(new MockSMTPMailer() {
            @Override
            public boolean mail(Email email, String smtpUsername, String smtpPassword) {
                System.out.println("in MockSMTPMailer.mail");
                Assert.assertEquals(email.getAttachments().size(), 1);
                sentEmail.add(true);
                return true;
            }
        }, network, crypto);
        String smtpUsername = "";
        String smtpPassword = "";
        sender.sendEmails(userContext.username, userContext.username + "@example.com",smtpUsername, smtpPassword, newUser.right);
        Assert.assertTrue(sentEmail.size() > 0);
        App emailApp = App.init(userContext, "email").join();
        EmailClient client = EmailClient.load(emailApp, crypto).join();
        List<EmailMessage> emailsSent = client.getNewSent().join();
        Assert.assertTrue(emailsSent.size() == 1);
        EmailMessage msg = emailsSent.get(0);
        client.moveToPrivateSent(msg).join();
        byte[] attachment2 =  client.getAttachment(msg.attachments.get(0).uuid).join();
        String readAttachmentContents = new String(attachment2);
        Assert.assertTrue(attachmentContent.equals(readAttachmentContents));
    }

    @Test
    public void receiveTest() {
        Pair<UserContext, SecretLink> newUser = createNewEmailUser();
        UserContext userContext = newUser.left;
        String attachmentContent = "hello!";
        byte[] attachmentData = attachmentContent.getBytes();
        String emailAddress = userContext.username + "@example.com";
        Email event = EmailBuilder.startingBlank()
                .fixingMessageId("email-id")
                .from("a@example.com")
                .to(emailAddress)
                .withSubject("hello")
                .withPlainText("email contents")
                .withAttachment("filename.txt", attachmentData, "text/plain")
                .buildEmail();

        MimeMessage mimeMessage = org.simplejavamail.converter.EmailConverter.emailToMimeMessage(event);
        Random random = new Random();
        Supplier<String> messageIdSupplier = () -> "<" + Math.abs(random.nextInt(Integer.MAX_VALUE -1)) + "@example.com>";
        EmailRetriever retriever = new EmailRetriever(new MockIMAPClient() {
            @Override
            public void retrieveEmails(String username, String password, Optional<Path> keepRemoteState,
                                       Function<MimeMessage, Boolean> uploadFunc) throws MessagingException {
                System.out.println("in MockIMAPClient.retrieveEmails");
                uploadFunc.apply(mimeMessage);
            }
        }, network, crypto);
        retriever.retrieveEmailsFromServer(userContext.username, emailAddress, messageIdSupplier,
                "imapUsername", "imapPwd", Optional.empty(), 100, newUser.right);

        App emailApp = App.init(userContext, "email").join();
        EmailClient client = EmailClient.load(emailApp, crypto).join();

        List<EmailMessage> incoming = client.getNewIncoming().join();
        Assert.assertTrue("received email", ! incoming.isEmpty());
        EmailMessage msg = incoming.get(0);
        Assert.assertTrue(msg.attachments.size() > 0);
        client.moveToPrivateInbox(msg).join();
        byte[] attachment =  client.getAttachment(msg.attachments.get(0).uuid).join();
        String readAttachmentContents = new String(attachment);
        Assert.assertTrue(attachmentContent.equals(readAttachmentContents));
    }

    public static byte[] randomData(int length) {
        byte[] data = new byte[length];
        random.nextBytes(data);
        return data;
    }

    private static UserContext ensureSignedUp(String username, String password, NetworkAccess network, Crypto crypto) {
        boolean isRegistered = network.isUsernameRegistered(username).join();
        if (isRegistered)
            return UserContext.signIn(username, password, MockTest::noMfa, network, crypto).join();
        return UserContext.signUp(username, password, "", network, crypto).join();
    }

    private static CompletableFuture<MultiFactorAuthResponse> noMfa(MultiFactorAuthRequest req) {
        throw new IllegalStateException("Unsupported!");
    }

    private static Args buildArgs() {
        try {
            Path peergosDir = Files.createTempDirectory("peergos");
            return Args.parse(new String[]{
                    "-port", Integer.toString(freePort()),
                    "-proxy-target", "/ip4/127.0.0.1/tcp/" + freePort(),
                    "-gateway-port", Integer.toString(freePort()),
                    "-ipfs-api-address", "/ip4/127.0.0.1/tcp/" + freePort(),
                    "-ipfs-gateway-address", "/ip4/127.0.0.1/tcp/" + freePort(),
                    "-ipfs-swarm-port", Integer.toString(freePort()),
                    "-ipfs.metrics.port", Integer.toString(freePort()),
                    "-admin-usernames", "peergos",
                    "-log-to-console", "true",
                    "-enable-gc", "true",
                    "-gc.period.millis", "60000",
                    "max-users", "10000",
                    "max-daily-signups", "20000",
                    Main.PEERGOS_PATH, peergosDir.toString(),
                    "peergos.password", "testpassword",
                    "pki.keygen.password", "testpkipassword",
                    "pki.keyfile.password", "testpassword",
            });
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
