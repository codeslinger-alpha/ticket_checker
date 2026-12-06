package com.ticket_checker;

import jakarta.activation.DataHandler;
import jakarta.mail.*;
import jakarta.mail.event.MessageCountAdapter;
import jakarta.mail.event.MessageCountEvent;
import jakarta.mail.internet.*;
import jakarta.mail.util.ByteArrayDataSource;

import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import org.eclipse.angus.mail.imap.IMAPFolder;

import java.io.*;
import java.nio.charset.StandardCharsets;

public class MailService {

    private final String email;
    private final String appPassword;
    private final Session session;

    public MailService(String email, String appPassword) {
        this.email = email;
        this.appPassword = appPassword;

        Properties props = new Properties();

        // SMTP - Sending
        props.put("mail.smtp.host", "smtp.gmail.com");
        props.put("mail.smtp.port", "587");
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.starttls.enable", "true");
        props.put("mail.smtp.starttls.required", "true"); // never fall back to plaintext
        props.put("mail.smtp.ssl.checkserveridentity", "true");
        props.put("mail.smtp.connectiontimeout", "15000");
        props.put("mail.smtp.timeout", "60000");
        props.put("mail.smtp.writetimeout", "60000");

        // IMAP - Receiving
        // We open the store as "imaps", so the keys must use the mail.imaps.* prefix
        // (the old mail.imap.* keys were ignored for that protocol).
        props.put("mail.imaps.host", "imap.gmail.com");
        props.put("mail.imaps.port", "993");
        props.put("mail.imaps.connectiontimeout", "15000");
        // Deliberately no mail.imaps.timeout: a socket read timeout would kill the
        // long-running IDLE connection used by waitForMail().

        // Encode non-ASCII attachment file names (RFC 2231) instead of mangling them
        props.put("mail.mime.encodefilename", "true");

        this.session = Session.getInstance(props,
                new Authenticator() {
                    @Override
                    protected PasswordAuthentication getPasswordAuthentication() {
                        return new PasswordAuthentication(
                                MailService.this.email,
                                MailService.this.appPassword);
                    }
                });
    }

    // ---------------- SEND MAIL ----------------

    public void sendMail(
            String subject,
            String msg,
            String... receivers) throws MessagingException {

        send(subject, msg, false, receivers);
    }

    public void sendHTMLMail(
            String subject,
            String html,
            String... receivers) throws MessagingException {

        send(subject, html, true, receivers);
    }

    public void sendMailWithAttachments(
            String subject,
            String msg,
            String[] receivers,
            String... filePaths) throws MessagingException, IOException {

        if (receivers == null || receivers.length == 0)
            return;

        MimeMessage message = newMessage(subject, receivers);

        MimeMultipart multipart = new MimeMultipart();

        // Email body
        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText(msg, "UTF-8");

        multipart.addBodyPart(textPart);

        // Attachments
        for (String path : filePaths) {

            File file = new File(path);

            if (!file.exists() || !file.isFile())
                throw new FileNotFoundException(path);

            MimeBodyPart attachment = new MimeBodyPart();

            attachment.attachFile(file);

            multipart.addBodyPart(attachment);
        }

        message.setContent(multipart);

        Transport.send(message);
    }

    public void sendMailWithBytes(
            String subject,
            String msg,
            String[] receivers,
            byte[] data,
            String fileName,
            String mimeType) throws MessagingException {

        if (receivers == null || receivers.length == 0)
            return;

        MimeMessage message = newMessage(subject, receivers);

        MimeMultipart multipart = new MimeMultipart();

        // Text body
        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText(msg, "UTF-8");
        multipart.addBodyPart(textPart);

        // Byte array attachment
        MimeBodyPart attachment = new MimeBodyPart();

        attachment.setDataHandler(new DataHandler(
                new ByteArrayDataSource(data, mimeType)));

        attachment.setFileName(fileName);
        attachment.setDisposition(MimeBodyPart.ATTACHMENT);

        multipart.addBodyPart(attachment);

        message.setContent(multipart);

        Transport.send(message);
    }

    private void send(
            String subject,
            String content,
            boolean isHTML,
            String... receivers) throws MessagingException {

        if (receivers == null || receivers.length == 0)
            return;

        MimeMessage message = newMessage(subject, receivers);

        if (isHTML)
            message.setContent(content, "text/html; charset=UTF-8");
        else
            message.setText(content, "UTF-8");

        Transport.send(message);
    }

    // Shared header setup for all outgoing messages
    private MimeMessage newMessage(String subject, String[] receivers)
            throws MessagingException {

        MimeMessage message = new MimeMessage(session);

        message.setFrom(new InternetAddress(email));
        message.setRecipients(
                Message.RecipientType.TO,
                InternetAddress.parse(String.join(",", receivers)));
        message.setSubject(subject, "UTF-8");

        return message;
    }

    // ---------------- RECEIVE MAIL ----------------

    public List<Mail> receiveMails(int limit)
            throws MessagingException, IOException {

        List<Mail> mails = new ArrayList<>();

        if (limit <= 0)
            return mails;

        Store store = session.getStore("imaps");

        try {
            store.connect(
                    "imap.gmail.com",
                    email,
                    appPassword);

            Folder inbox = store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);

            int total = inbox.getMessageCount();

            if (total == 0)
                return mails;

            // Only touch the last `limit` messages instead of loading the whole mailbox
            int start = Math.max(1, total - limit + 1);
            Message[] messages = inbox.getMessages(start, total);

            // Batch-fetch headers and body structure in one go instead of one
            // round trip per message
            FetchProfile profile = new FetchProfile();
            profile.add(FetchProfile.Item.ENVELOPE);
            profile.add(FetchProfile.Item.CONTENT_INFO);
            inbox.fetch(messages, profile);

            // Newest first
            for (int i = messages.length - 1; i >= 0; i--)
                mails.add(toMail(messages[i]));

        } finally {
            // Closing the store also closes the folder
            closeQuietly(store);
        }

        return mails;
    }

    private Mail toMail(Message message)
            throws MessagingException, IOException {

        Address[] from = message.getFrom();

        // getFrom() may return null *or* an empty array
        String sender = (from == null || from.length == 0)
                ? ""
                : from[0].toString();

        return new Mail(
                message.getSubject(),
                sender,
                message.getSentDate(),
                getText(message));
    }

    // Extract text from MIME messages (prefers text/plain, falls back to HTML)
    private String getText(Part part)
            throws MessagingException, IOException {

        if (part.isMimeType("text/plain") || part.isMimeType("text/html"))
            return contentAsString(part);

        if (part.isMimeType("multipart/*")) {

            Multipart multipart = (Multipart) part.getContent();

            // 1st choice: a plain-text body part (ignoring attached .txt files)
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart body = multipart.getBodyPart(i);

                if (body.isMimeType("text/plain") && !isAttachment(body))
                    return contentAsString(body);
            }

            // 2nd choice: first non-attachment part that yields any text.
            // Handles nested multiparts (mixed -> alternative -> plain/html)
            // and attachments that appear before the body.
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart body = multipart.getBodyPart(i);

                if (isAttachment(body))
                    continue;

                String text = getText(body);

                if (!text.isEmpty())
                    return text;
            }
        }

        return "";
    }

    private static boolean isAttachment(Part part) throws MessagingException {
        return Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition());
    }

    // text/* content is normally a String, but Jakarta Mail hands back a raw
    // InputStream when it can't decode the charset - don't ClassCastException on that
    private static String contentAsString(Part part)
            throws MessagingException, IOException {

        Object content = part.getContent();

        if (content instanceof String s)
            return s;

        if (content instanceof InputStream raw) {
            try (InputStream in = raw) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }

        return "";
    }
    
    public Optional<Mail> waitForMail(
            long timeout,
            TimeUnit unit,
            Predicate<Mail> condition)
            throws MessagingException, IOException, InterruptedException {

        Store store = session.getStore("imaps");
        store.connect("imap.gmail.com", email, appPassword);

        // From here on the store is always closed, even if opening the folder fails
        try {
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);

            CountDownLatch matched = new CountDownLatch(1);

            AtomicReference<Mail> result = new AtomicReference<>();
            AtomicReference<Exception> error = new AtomicReference<>();
            AtomicBoolean stop = new AtomicBoolean(false);

            // Listen for newly received messages
            inbox.addMessageCountListener(new MessageCountAdapter() {
                @Override
                public void messagesAdded(MessageCountEvent event) {
                    for (Message message : event.getMessages()) {
                        try {
                            Mail mail = toMail(message);

                            if (condition.test(mail)
                                    && result.compareAndSet(null, mail)) {
                                matched.countDown();
                                return;
                            }

                        } catch (Exception e) {
                            error.compareAndSet(null, e);
                            matched.countDown();
                            return;
                        }
                    }
                }
            });

            Thread idleThread = new Thread(() -> {
                while (!stop.get()) {
                    try {
                        inbox.idle(true);
                    } catch (MessagingException | IllegalStateException e) {
                        // IllegalStateException: folder was closed by the cleanup
                        // below between the stop check and idle(); expected then.
                        if (!stop.get()) {
                            error.compareAndSet(null, e);
                            matched.countDown();
                        }
                        break;
                    }
                }
            }, "imap-idle");

            // Never keep the JVM alive just because IDLE is stuck
            idleThread.setDaemon(true);

            try {
                idleThread.start();

                // Wait for a matching email or timeout
                matched.await(timeout, unit);

                // A match wins over any error that raced with it
                Mail mail = result.get();
                if (mail != null)
                    return Optional.of(mail);

                Exception failure = error.get();

                if (failure instanceof MessagingException e)
                    throw e;

                if (failure instanceof IOException e)
                    throw e;

                if (failure instanceof RuntimeException e)
                    throw e;

                if (failure != null)
                    throw new RuntimeException(failure);

                return Optional.empty();

            } finally {
                stop.set(true);

                // Closing the folder terminates an ongoing IDLE. It can throw if the
                // connection is already dead; that must not mask the real result
                // or skip the remaining cleanup.
                try {
                    if (inbox.isOpen())
                        inbox.close(false);
                } catch (MessagingException ignored) {
                    // connection already gone
                }

                // Wait for IDLE thread termination
                idleThread.join(5000);

                if (idleThread.isAlive()) {
                    closeQuietly(store);
                    idleThread.join(5000);
                }
            }

        } finally {
            closeQuietly(store);
        }
    }

    private static void closeQuietly(Store store) {
        try {
            if (store != null && store.isConnected())
                store.close();
        } catch (MessagingException ignored) {
            // nothing useful to do; don't mask the original outcome
        }
    }

    // ---------------- MAIL DATA CLASS ----------------

    public static class Mail {

        public final String subject;
        public final String sender;
        public final Date date;
        public final String body;

        public Mail(String subject, String sender,
                Date date, String body) {

            this.subject = subject;
            this.sender = sender;
            this.date = date;
            this.body = body;
        }

        @Override
        public String toString() {
            return "From: " + sender +
                    "\nSubject: " + subject +
                    "\nDate: " + date +
                    "\n\n" + body;
        }
    }
}