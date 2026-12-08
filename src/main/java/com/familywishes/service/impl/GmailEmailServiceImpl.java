package com.familywishes.service.impl;

import com.familywishes.dto.CommonDtos.PagedResponse;
import com.familywishes.dto.EmailDtos;
import com.familywishes.dto.EmailImage;
import com.familywishes.entity.EmailLog;
import com.familywishes.entity.EventTypeSeed;
import com.familywishes.entity.enums.EmailStatus;
import com.familywishes.entity.enums.EmailType;
import com.familywishes.exception.NotFoundException;
import com.familywishes.repository.EmailLogRepository;
import com.familywishes.repository.EventTypeSeedRepository;
import com.familywishes.repository.UserRepository;
import com.familywishes.service.GmailEmailService;
import com.familywishes.util.EmailTemplateBuilder;
import com.familywishes.util.MediaContentTypes;
import com.google.api.services.gmail.Gmail;
import com.google.api.services.gmail.model.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.util.ByteArrayDataSource;
import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class GmailEmailServiceImpl implements GmailEmailService {
  private final EmailLogRepository logRepository;
  private final UserRepository userRepository;
  private final EventTypeSeedRepository eventTypeSeedRepository;

  private final Gmail gmail;
  private final SupabaseStorageService supabaseStorageService;
  private final EmailImageService emailImageService;
  private final EmailTemplateBuilder emailTemplateBuilder;

  @Value("${gmail.from-email}")
  private String senderEmail;

  @Value("${scheduler.time-zone:Asia/Kolkata}")
  private String schedulerTimeZone;

  private static final List<EmailType> SENSITIVE_TYPES =
      List.of(EmailType.OTP, EmailType.FORGOT_PASSWORD, EmailType.CIRCLE_REQUEST);

  private static final List<EmailType> NON_SENSITIVE_TYPES =
      List.of(EmailType.GOOD_MORNING, EmailType.GOOD_NIGHT, EmailType.BIRTHDAY, EmailType.EVENT);

  // ==========================
  // SEND EMAIL
  // ==========================

  @Override
  @Async
  public void sendEmailWithAttachments(
      String to, String subject, String html, Long logId, byte[] image) {
    sendEmailWithAttachments(to, subject, html, logId, image, null);
  }

  @Override
  @Async
  public void sendEmailWithAttachments(
      String to, String subject, String html, Long logId, byte[] image, EmailType emailType) {

    EmailType resolvedType = emailType != null ? emailType : classifyEmailType(subject, html);
    EmailLog logEntry =
        logId == null
            ? createPendingEmailLog(to, subject, resolvedType)
            : logRepository.findById(logId).orElseThrow();

    if (emailType != null) {
      logEntry.setEmailType(emailType);
    } else if (logEntry.getEmailType() == null) {
      logEntry.setEmailType(classifyEmailType(subject, html));
    }

    deliver(to, subject, html, logEntry, image, null, null);
  }

  @Override
  @Async
  public void sendEmailWithCsvAttachment(
      String to, String subject, String html, String fileName, byte[] csv) {
    EmailLog logEntry = createPendingEmailLog(to, subject, EmailType.REPORT);
    deliver(to, subject, html, logEntry, null, fileName, csv);
  }

  private void deliver(
      String to,
      String subject,
      String html,
      EmailLog logEntry,
      byte[] image,
      String attachmentName,
      byte[] attachment) {
    try {
      byte[] signatureImage = supabaseStorageService.getEmailSignatureImage();
      String signatureSource =
          signatureImage != null && signatureImage.length > 0
              ? "cid:emailSignature"
              : supabaseStorageService.getEmailSignatureUrl();
      String finalHtml = emailTemplateBuilder.build(html, signatureSource);
      byte[] imageForEmail = resolveImageForEmail(logEntry, image);
      MimeMessage mimeMessage =
          createMimeMessage(
              to, subject, finalHtml, imageForEmail, signatureImage, attachmentName, attachment);

      ByteArrayOutputStream buffer = new ByteArrayOutputStream();

      mimeMessage.writeTo(buffer);

      String encodedEmail = Base64.getUrlEncoder().encodeToString(buffer.toByteArray());

      Message message = new Message();

      message.setRaw(encodedEmail);

      gmail.users().messages().send("me", message).execute();

      logEntry.setBody(html);
      if (image != null) {
        logEntry.setImageUrl(
            supabaseStorageService.uploadEmailImage(image, logEntry.getEmailType()));
      }
      logEntry.setStatus(EmailStatus.SENT);

      logEntry.setSentAt(LocalDateTime.now(ZoneId.of(schedulerTimeZone)));

      log.info("Email sent successfully to {}", to);

    } catch (Exception e) {

      log.error("mail send failed", e);

      logEntry.setStatus(EmailStatus.FAILED);

      logEntry.setBody(html);
      if (image != null) {
        logEntry.setImageUrl(
            supabaseStorageService.uploadEmailImage(image, logEntry.getEmailType()));
      }
      logEntry.setRetryCount(logEntry.getRetryCount() + 1);

      logEntry.setErrorMessage(e.getMessage());
    }

    logRepository.save(logEntry);
  }

  private byte[] resolveImageForEmail(EmailLog logEntry, byte[] incomingImage) {
    if (incomingImage != null && incomingImage.length > 0) {
      return incomingImage;
    }

    return supabaseStorageService.downloadImage(logEntry.getImageUrl());
  }

  // ==========================
  // CREATE MIME MESSAGE
  // ==========================

  private MimeMessage createMimeMessage(
      String to,
      String subject,
      String html,
      byte[] image,
      byte[] signatureImage,
      String attachmentName,
      byte[] attachment)
      throws Exception {

    Session session = Session.getInstance(new Properties(), null);

    MimeMessage message = new MimeMessage(session);

    message.setFrom(new InternetAddress(senderEmail));

    message.addRecipient(jakarta.mail.Message.RecipientType.TO, new InternetAddress(to));

    message.setSubject(subject);

    MimeMultipart multipart = new MimeMultipart("related");

    MimeBodyPart htmlPart = new MimeBodyPart();

    htmlPart.setContent(html, "text/html");

    multipart.addBodyPart(htmlPart);

    // Uploaded media: images are shown inline, other types (video, PDF, ...) are attached.
    if (image != null) {

      String mediaType = MediaContentTypes.detect(image);

      MimeBodyPart mediaPart = new MimeBodyPart();

      mediaPart.setDataHandler(
          new jakarta.activation.DataHandler(new ByteArrayDataSource(image, mediaType)));

      if (MediaContentTypes.isImage(mediaType)) {

        mediaPart.setHeader("Content-ID", "<birthdayImage>");

      } else {

        mediaPart.setFileName("wish-media" + MediaContentTypes.fileExtension(mediaType));
      }

      multipart.addBodyPart(mediaPart);
    }

    if (signatureImage != null && signatureImage.length > 0) {

      MimeBodyPart signaturePart = new MimeBodyPart();

      signaturePart.setDataHandler(
          new jakarta.activation.DataHandler(new ByteArrayDataSource(signatureImage, "image/png")));

      signaturePart.setHeader("Content-ID", "<emailSignature>");

      multipart.addBodyPart(signaturePart);
    }

    if (attachment != null && attachment.length > 0) {
      MimeMultipart mixed = new MimeMultipart("mixed");

      MimeBodyPart relatedPart = new MimeBodyPart();
      relatedPart.setContent(multipart);
      mixed.addBodyPart(relatedPart);

      MimeBodyPart attachmentPart = new MimeBodyPart();
      attachmentPart.setDataHandler(
          new jakarta.activation.DataHandler(
              new ByteArrayDataSource(attachment, "text/csv; charset=UTF-8")));
      attachmentPart.setFileName(
          attachmentName == null || attachmentName.isBlank() ? "report.csv" : attachmentName);
      attachmentPart.setDisposition("attachment");
      mixed.addBodyPart(attachmentPart);

      message.setContent(mixed);
    } else {
      message.setContent(multipart);
    }

    return message;
  }

  // ==========================
  // RETRY
  // ==========================

  @Override
  public void retryFailed() {

    logRepository
        .findByStatusAndRetryCountLessThan(EmailStatus.FAILED, 3)
        .forEach(
            log ->
                sendEmailWithAttachments(
                    log.getRecipientEmail(), log.getSubject(), log.getBody(), log.getId(), null));
  }

  // ==========================
  // STATUS
  // ==========================

  @Override
  public PagedResponse<EmailDtos.EmailStatusResponse> getStatusWithFilters(
      int page,
      int size,
      String searchKey,
      List<EmailStatus> statuses,
      List<EmailType> emailTypes,
      List<String> recipients,
      String requesterEmail,
      boolean isAdmin,
      String sortBy,
      String sortDir) {
    PageRequest pageRequest = createPageRequest(page, size, sortBy, sortDir);
    String normalizedSearchKey = normalizeSearchKey(searchKey);
    String targetEmail = isAdmin ? null : requesterEmail;

    List<EmailStatus> cleanStatuses = (statuses == null || statuses.isEmpty()) ? null : statuses;
    List<EmailType> cleanTypes = (emailTypes == null || emailTypes.isEmpty()) ? null : emailTypes;
    List<String> cleanRecipients =
        recipients == null
            ? null
            : recipients.stream()
                .filter(recipient -> recipient != null && !recipient.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
    if (cleanRecipients != null && cleanRecipients.isEmpty()) {
      cleanRecipients = null;
    }

    Page<EmailLog> logPage =
        logRepository.findAllByFilters(
            normalizedSearchKey,
            targetEmail,
            cleanRecipients,
            cleanStatuses,
            cleanTypes,
            pageRequest);

    return toPagedResponse(logPage);
  }

  @Override
  public List<String> listRecipientEmails(int limit, List<EmailType> emailTypes) {
    int safeLimit = Math.max(1, Math.min(limit, 1000));
    List<EmailType> cleanTypes = (emailTypes == null || emailTypes.isEmpty()) ? null : emailTypes;

    Map<String, String> unique = new LinkedHashMap<>();
    for (String email :
        logRepository.findDistinctRecipientEmails(cleanTypes, PageRequest.of(0, safeLimit))) {
      if (email == null || email.isBlank()) {
        continue;
      }
      String trimmed = email.trim();
      unique.putIfAbsent(trimmed.toLowerCase(Locale.ROOT), trimmed);
    }
    return unique.values().stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
  }

  private PageRequest createPageRequest(int page, int size, String sortBy, String sortDir) {
    Sort.Direction direction =
        "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
    String normalizedSortBy = (sortBy == null || sortBy.isBlank()) ? "id" : sortBy.trim();
    return PageRequest.of(page, size, Sort.by(direction, normalizedSortBy));
  }

  private String normalizeSearchKey(String searchKey) {
    return searchKey == null ? "" : searchKey.trim();
  }

  private PagedResponse<EmailDtos.EmailStatusResponse> toPagedResponse(Page<EmailLog> logPage) {
    return new PagedResponse<>(
        logPage.getContent().stream().map(this::toEmailStatusResponse).toList(),
        logPage.getNumber(),
        logPage.getSize(),
        logPage.getTotalElements(),
        logPage.getTotalPages(),
        logPage.hasNext(),
        logPage.hasPrevious());
  }

  @Override
  public PagedResponse<EmailDtos.EmailStatusResponse> getStatus(
      int page,
      int size,
      String searchKey,
      String mailTab,
      String requesterEmail,
      boolean isAdmin,
      String sortBy,
      String sortDir) {
    String normalizedSearchKey = searchKey == null ? "" : searchKey.trim();
    Sort.Direction direction =
        "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
    String normalizedSortBy = (sortBy == null || sortBy.isBlank()) ? "id" : sortBy.trim();
    PageRequest pageRequest = PageRequest.of(page, size, Sort.by(direction, normalizedSortBy));
    List<EmailType> filteredTypes = resolveNonSensitiveTypesFromTab(mailTab);

    Page<EmailLog> logs =
        isAdmin
            ? logRepository.findAllBySearchKeyAndEmailTypeIn(
                normalizedSearchKey, filteredTypes, pageRequest)
            : logRepository.findAllByRecipientEmailAndSearchKeyAndEmailTypeIn(
                requesterEmail, normalizedSearchKey, filteredTypes, pageRequest);

    return new PagedResponse<>(
        logs.getContent().stream().map(this::toEmailStatusResponse).toList(),
        logs.getNumber(),
        logs.getSize(),
        logs.getTotalElements(),
        logs.getTotalPages(),
        logs.hasNext(),
        logs.hasPrevious());
  }

  @Override
  public PagedResponse<EmailDtos.EmailStatusResponse> getOtpStatus(
      int page, int size, String searchKey, String sortBy, String sortDir) {
    return getAdminStatusByTypes(page, size, searchKey, sortBy, sortDir, List.of(EmailType.OTP));
  }

  @Override
  public PagedResponse<EmailDtos.EmailStatusResponse> getForgotPasswordStatus(
      int page, int size, String searchKey, String sortBy, String sortDir) {
    return getAdminStatusByTypes(
        page, size, searchKey, sortBy, sortDir, List.of(EmailType.FORGOT_PASSWORD));
  }

  @Override
  public PagedResponse<EmailDtos.EmailStatusResponse> getFestivalWishStatus(
      int page,
      int size,
      String searchKey,
      String requesterEmail,
      boolean isAdmin,
      String sortBy,
      String sortDir) {
    return getStatusByTypesForRole(
        page,
        size,
        searchKey,
        requesterEmail,
        isAdmin,
        sortBy,
        sortDir,
        List.of(EmailType.FESTIVAL_WISH));
  }

  @Override
  public PagedResponse<EmailDtos.EmailStatusResponse> getUnreadChatMessageStatus(
      int page,
      int size,
      String searchKey,
      String requesterEmail,
      boolean isAdmin,
      String sortBy,
      String sortDir) {
    return getStatusByTypesForRole(
        page,
        size,
        searchKey,
        requesterEmail,
        isAdmin,
        sortBy,
        sortDir,
        List.of(EmailType.UNREAD_CHAT_MESSAGE));
  }

  @Override
  public EmailDtos.EmailStatusResponse getStatusById(Long id, String requesterEmail) {
    EmailLog log =
        logRepository.findById(id).orElseThrow(() -> new NotFoundException("Email log not found"));

    if (log.getRecipientEmail() == null
        || !log.getRecipientEmail().equalsIgnoreCase(requesterEmail)) {
      throw new NotFoundException("Email log not found");
    }
    if (SENSITIVE_TYPES.contains(log.getEmailType())) {
      throw new NotFoundException("Email log not found");
    }

    return toEmailStatusResponse(log);
  }

  @Override
  public EmailImage getImage(Long id, String requesterEmail, boolean isAdmin) {
    EmailLog log =
        logRepository.findById(id).orElseThrow(() -> new NotFoundException("Email log not found"));

    if (!isAdmin && !canNonAdminView(log, requesterEmail)) {
      throw new NotFoundException("Email log not found");
    }
    if (!hasImage(log)) {
      throw new NotFoundException("This email has no image");
    }
    EmailImage image = emailImageService.load(id, log.getImageUrl());
    if (image == null) {
      throw new NotFoundException("The image is not available");
    }
    return image;
  }

  /** Same rule as getStatusById: your own emails, except OTP and password-reset ones. */
  private static boolean canNonAdminView(EmailLog log, String requesterEmail) {
    return log.getRecipientEmail() != null
        && log.getRecipientEmail().equalsIgnoreCase(requesterEmail)
        && !SENSITIVE_TYPES.contains(log.getEmailType());
  }

  public void deleteEmailStatus(Long id) {
    Optional<EmailLog> emailLogOptional = logRepository.findById(id);
    if (emailLogOptional.isPresent()) {
      logRepository.deleteById(id);
      emailImageService.evict(id);
      if (Objects.nonNull(emailLogOptional.get().getImageUrl())) {
        supabaseStorageService.deleteByPublicUrl(emailLogOptional.get().getImageUrl());
      }
    } else {
      throw new NotFoundException("Email Info not found for ID: " + id);
    }
  }

  @Override
  public void deleteEmailStatuses(java.util.List<Long> ids) {
    if (ids == null || ids.isEmpty()) {
      throw new com.familywishes.exception.BadRequestException(
          "At least one email status id is required");
    }
    ids.stream().distinct().forEach(this::deleteEmailStatus);
  }

  @Override
  public void sendTestEmail(String to) {
    sendEmailWithAttachments(
        to, "Test Email", "<h3>Golden Greetings Gmail API test</h3>", null, null);
  }

  @Override
  public void sendEmailNow(EmailDtos.SendEmailNowRequest request) {
    userRepository
        .findByEmailAndDeletedFalse(request.userEmail())
        .orElseThrow(() -> new NotFoundException("User not found"));

    EventTypeSeed eventTypeSeed =
        eventTypeSeedRepository
            .findByCodeAndActiveTrue(request.eventTypeCode().trim().toUpperCase(Locale.ROOT))
            .orElseThrow(() -> new NotFoundException("Event type not found"));

    String htmlBody =
        "<p><strong>Event Type:</strong> "
            + eventTypeSeed.getDisplayName()
            + " ("
            + eventTypeSeed.getCode()
            + ")</p><br/>"
            + request.body();

    EmailLog logEntry =
        createPendingEmailLog(request.userEmail(), request.subject(), EmailType.EVENT);
    sendEmailWithAttachments(
        request.userEmail(), request.subject(), htmlBody, logEntry.getId(), null);
  }

  /** The list endpoints only say whether an image exists; it is fetched via {@link #getImage}. */
  private static boolean hasImage(EmailLog log) {
    return log.getImageUrl() != null && !log.getImageUrl().isBlank();
  }

  private EmailDtos.EmailStatusResponse toEmailStatusResponse(EmailLog log) {
    return new EmailDtos.EmailStatusResponse(
        log.getId(),
        log.getRecipientEmail(),
        log.getSubject(),
        log.getBody(),
        hasImage(log),
        log.getStatus().name(),
        log.getEmailType() == null ? EmailType.EVENT.name() : log.getEmailType().name(),
        log.getSentAt());
  }

  private PagedResponse<EmailDtos.EmailStatusResponse> getAdminStatusByTypes(
      int page, int size, String searchKey, String sortBy, String sortDir, List<EmailType> types) {
    String normalizedSearchKey = searchKey == null ? "" : searchKey.trim();
    Sort.Direction direction =
        "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
    String normalizedSortBy = (sortBy == null || sortBy.isBlank()) ? "id" : sortBy.trim();
    PageRequest pageRequest = PageRequest.of(page, size, Sort.by(direction, normalizedSortBy));

    Page<EmailLog> logs =
        logRepository.findAllBySearchKeyAndEmailTypeIn(normalizedSearchKey, types, pageRequest);

    return new PagedResponse<>(
        logs.getContent().stream().map(this::toEmailStatusResponse).toList(),
        logs.getNumber(),
        logs.getSize(),
        logs.getTotalElements(),
        logs.getTotalPages(),
        logs.hasNext(),
        logs.hasPrevious());
  }

  private PagedResponse<EmailDtos.EmailStatusResponse> getStatusByTypesForRole(
      int page,
      int size,
      String searchKey,
      String requesterEmail,
      boolean isAdmin,
      String sortBy,
      String sortDir,
      List<EmailType> types) {
    String normalizedSearchKey = searchKey == null ? "" : searchKey.trim();
    Sort.Direction direction =
        "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
    String normalizedSortBy = (sortBy == null || sortBy.isBlank()) ? "id" : sortBy.trim();
    PageRequest pageRequest = PageRequest.of(page, size, Sort.by(direction, normalizedSortBy));

    Page<EmailLog> logs =
        isAdmin
            ? logRepository.findAllBySearchKeyAndEmailTypeIn(
                normalizedSearchKey, types, pageRequest)
            : logRepository.findAllByRecipientEmailAndSearchKeyAndEmailTypeIn(
                requesterEmail, normalizedSearchKey, types, pageRequest);

    return new PagedResponse<>(
        logs.getContent().stream().map(this::toEmailStatusResponse).toList(),
        logs.getNumber(),
        logs.getSize(),
        logs.getTotalElements(),
        logs.getTotalPages(),
        logs.hasNext(),
        logs.hasPrevious());
  }

  private List<EmailType> resolveNonSensitiveTypesFromTab(String mailTab) {
    String normalizedTab = mailTab == null ? "ALL" : mailTab.trim().toUpperCase(Locale.ROOT);

    return switch (normalizedTab) {
      case "GOOD_MORNING" -> List.of(EmailType.GOOD_MORNING);
      case "GOOD_NIGHT" -> List.of(EmailType.GOOD_NIGHT);
      case "BIRTHDAY" -> List.of(EmailType.BIRTHDAY);
      case "EVENT" -> List.of(EmailType.EVENT);
      default -> NON_SENSITIVE_TYPES;
    };
  }

  private EmailType classifyEmailType(String subject, String html) {
    String content =
        ((subject == null ? "" : subject) + " " + (html == null ? "" : html)).toLowerCase();

    if (content.contains("otp")) {
      return EmailType.OTP;
    }
    if (content.contains("reset your")
        || content.contains("forgot password")
        || content.contains("password reset")) {
      return EmailType.FORGOT_PASSWORD;
    }
    if (content.contains("good morning")) {
      return EmailType.GOOD_MORNING;
    }
    if (content.contains("good night")) {
      return EmailType.GOOD_NIGHT;
    }
    if (content.contains("birthday")) {
      return EmailType.BIRTHDAY;
    }
    if (content.contains("festival")) {
      return EmailType.FESTIVAL_WISH;
    }
    if (content.contains("unread") && content.contains("chat")) {
      return EmailType.UNREAD_CHAT_MESSAGE;
    }
    if (content.contains("circle")) {
      return EmailType.CIRCLE_REQUEST;
    }

    return EmailType.EVENT;
  }

  private com.familywishes.entity.User resolveRecipientUser(String to) {
    if (to == null || to.isBlank()) {
      return null;
    }
    return userRepository.findByEmailAndDeletedFalse(to).orElse(null);
  }

  private EmailLog createPendingEmailLog(String to, String subject, EmailType emailType) {
    return logRepository.save(
        EmailLog.builder()
            .recipientUser(resolveRecipientUser(to))
            .subject(subject)
            .status(EmailStatus.PENDING)
            .emailType(emailType)
            .retryCount(0)
            .build());
  }
}
