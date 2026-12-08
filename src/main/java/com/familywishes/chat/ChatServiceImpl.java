package com.familywishes.chat;

import static com.familywishes.chat.ChatDtos.*;

import com.familywishes.dto.CommonDtos.PagedResponse;
import com.familywishes.entity.User;
import com.familywishes.exception.BadRequestException;
import com.familywishes.exception.NotFoundException;
import com.familywishes.repository.UserRepository;
import com.familywishes.service.CircleService;
import com.familywishes.service.impl.SupabaseStorageService;
import com.familywishes.util.MediaContentTypes;
import com.familywishes.util.MediaValidation;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Service
@RequiredArgsConstructor
public class ChatServiceImpl implements ChatService {
  private final ChatMessageRepository chatMessageRepository;
  private final UserRepository userRepository;
  private final SupabaseStorageService storageService;
  private final ChatRealtimePublisher realtimePublisher;
  private final CircleService circleService;

  @Value("${scheduler.time-zone:Asia/Kolkata}")
  private String schedulerTimeZone;

  /** When true, users may only message people in their circle. On by default. */
  @Value("${app.chat.circles-only:true}")
  private boolean circlesOnlyChat;

  @Override
  public List<ChatUserResponse> listAvailableUsers() {
    markStaleUsersOffline();
    User me = currentUser();
    return userRepository.findAll().stream()
        .filter(u -> !u.isDeleted() && u.isActive() && !u.getId().equals(me.getId()))
        .map(
            u ->
                new ChatUserResponse(
                    u.getId(),
                    u.getName(),
                    u.getEmail(),
                    !u.isDeleted() && u.isActive(),
                    isEffectivelyOnline(u),
                    u.getLastSeenAt(),
                    resolveProfilePictureUrl(u)))
        .toList();
  }

  @Override
  public PagedResponse<ChatUserResponse> listAvailableUsers(
      int page, int size, String searchKey, String sortBy, String sortDir) {
    markStaleUsersOffline();
    User me = currentUser();
    Sort sort = resolveUserSort(sortBy, sortDir);
    var pageResult =
        userRepository.findChatUsers(
            me.getId(),
            false,
            searchKey == null ? "" : searchKey.trim(),
            PageRequest.of(Math.max(page, 0), Math.max(size, 1), sort));

    return new PagedResponse<>(
        pageResult.getContent().stream()
            .map(
                u ->
                    new ChatUserResponse(
                        u.getId(),
                        u.getName(),
                        u.getEmail(),
                        !u.isDeleted() && u.isActive(),
                        isEffectivelyOnline(u),
                        u.getLastSeenAt(),
                        resolveProfilePictureUrl(u)))
            .toList(),
        pageResult.getNumber(),
        pageResult.getSize(),
        pageResult.getTotalElements(),
        pageResult.getTotalPages(),
        pageResult.hasNext(),
        pageResult.hasPrevious());
  }

  @Override
  public List<ChatUserResponse> listActiveUsers() {
    markStaleUsersOffline();
    User me = currentUser();
    return userRepository.findAll().stream()
        .filter(
            u ->
                !u.isDeleted()
                    && u.isActive()
                    && isEffectivelyOnline(u)
                    && !u.getId().equals(me.getId()))
        .map(
            u ->
                new ChatUserResponse(
                    u.getId(),
                    u.getName(),
                    u.getEmail(),
                    !u.isDeleted() && u.isActive(),
                    isEffectivelyOnline(u),
                    u.getLastSeenAt(),
                    resolveProfilePictureUrl(u)))
        .toList();
  }

  @Override
  public PagedResponse<ChatUserResponse> listActiveUsers(
      int page, int size, String searchKey, String sortBy, String sortDir) {
    markStaleUsersOffline();
    User me = currentUser();
    Sort sort = resolveUserSort(sortBy, sortDir);
    var pageResult =
        userRepository.findChatUsers(
            me.getId(),
            true,
            searchKey == null ? "" : searchKey.trim(),
            PageRequest.of(Math.max(page, 0), Math.max(size, 1), sort));

    return new PagedResponse<>(
        pageResult.getContent().stream()
            .map(
                u ->
                    new ChatUserResponse(
                        u.getId(),
                        u.getName(),
                        u.getEmail(),
                        !u.isDeleted() && u.isActive(),
                        isEffectivelyOnline(u),
                        u.getLastSeenAt(),
                        resolveProfilePictureUrl(u)))
            .toList(),
        pageResult.getNumber(),
        pageResult.getSize(),
        pageResult.getTotalElements(),
        pageResult.getTotalPages(),
        pageResult.hasNext(),
        pageResult.hasPrevious());
  }

  @Override
  @Transactional
  public MessageResponse sendMessage(SendMessageRequest request, MultipartFile attachment) {
    User me = currentUser();
    User receiver =
        userRepository
            .findById(request.receiverId())
            .filter(u -> !u.isDeleted() && u.isActive())
            .orElseThrow(() -> new NotFoundException("Receiver not found"));

    ensureCanMessage(me.getId(), receiver.getId());

    String text = request.messageText() == null ? "" : request.messageText().trim();
    String encryptedMessage =
        request.encryptedMessage() == null ? null : request.encryptedMessage().trim();
    if (encryptedMessage != null && encryptedMessage.isBlank()) {
      encryptedMessage = null;
    }
    if (text.isBlank()
        && encryptedMessage == null
        && (attachment == null || attachment.isEmpty())) {
      throw new BadRequestException("Message text, encrypted payload or attachment is required");
    }
    String messageType =
        resolveMessageType(request.messageType(), attachment, encryptedMessage != null);

    Long conversationId = resolveConversationId(me.getId(), receiver.getId());
    String attachmentKey = null;
    String fileName = null;
    String contentType = null;

    if (attachment != null && !attachment.isEmpty()) {
      contentType = MediaValidation.validateAttachmentAndDetect(attachment);
      attachmentKey = storageService.uploadChatAttachment(attachment);
      fileName = attachment.getOriginalFilename();
    }

    LocalDateTime now = nowIst();
    Long messageId =
        chatMessageRepository.insertMessage(
            conversationId,
            me.getId(),
            receiver.getId(),
            request.replyToMessageId(),
            text,
            encryptedMessage,
            normalizeNullable(request.encryptionAlgorithm()),
            normalizeNullable(request.encryptionKeyId()),
            messageType,
            request.voiceDurationSeconds(),
            attachmentKey,
            fileName,
            contentType,
            now);

    String replyMessageText =
        request.replyToMessageId() == null
            ? null
            : chatMessageRepository.findReplyMessageText(
                request.replyToMessageId(), conversationId, me.getId());

    MessageResponse response =
        new MessageResponse(
            messageId,
            conversationId,
            me.getId(),
            receiver.getId(),
            request.replyToMessageId(),
            replyMessageText,
            text,
            encryptedMessage,
            normalizeNullable(request.encryptionAlgorithm()),
            normalizeNullable(request.encryptionKeyId()),
            messageType,
            request.voiceDurationSeconds(),
            attachmentKey,
            fileName,
            contentType,
            now,
            null,
            true);

    realtimePublisher.publishMessage(conversationId, response);
    return response;
  }

  @Override
  @Transactional
  public MessageResponse sendRealtimeMessage(
      Long senderId,
      Long receiverId,
      String messageText,
      String encryptedMessage,
      String encryptionAlgorithm,
      String encryptionKeyId,
      String messageType,
      Integer voiceDurationSeconds) {
    User sender =
        userRepository
            .findById(senderId)
            .filter(u -> !u.isDeleted() && u.isActive())
            .orElseThrow(() -> new NotFoundException("Sender not found"));

    User receiver =
        userRepository
            .findById(receiverId)
            .filter(u -> !u.isDeleted() && u.isActive())
            .orElseThrow(() -> new NotFoundException("Receiver not found"));

    ensureCanMessage(sender.getId(), receiver.getId());

    String text = messageText == null ? "" : messageText.trim();
    String normalizedEncryptedMessage = normalizeNullable(encryptedMessage);
    if (text.isBlank() && normalizedEncryptedMessage == null) {
      throw new BadRequestException("Message text or encrypted payload is required");
    }

    Long conversationId = resolveConversationId(sender.getId(), receiver.getId());
    LocalDateTime now = nowIst();
    String resolvedType = resolveMessageType(messageType, null, normalizedEncryptedMessage != null);
    Long messageId =
        chatMessageRepository.insertMessage(
            conversationId,
            sender.getId(),
            receiver.getId(),
            null,
            text,
            normalizedEncryptedMessage,
            normalizeNullable(encryptionAlgorithm),
            normalizeNullable(encryptionKeyId),
            resolvedType,
            voiceDurationSeconds,
            null,
            null,
            null,
            now);

    MessageResponse response =
        new MessageResponse(
            messageId,
            conversationId,
            sender.getId(),
            receiver.getId(),
            null,
            null,
            text,
            normalizedEncryptedMessage,
            normalizeNullable(encryptionAlgorithm),
            normalizeNullable(encryptionKeyId),
            resolvedType,
            voiceDurationSeconds,
            null,
            null,
            null,
            now,
            null,
            true);

    realtimePublisher.publishMessage(conversationId, response);
    return response;
  }

  @Override
  @Transactional
  public MessagePageResponse getConversationMessages(
      Long otherUserId, int page, int size, boolean markSeen) {
    User me = currentUser();
    User other =
        userRepository
            .findById(otherUserId)
            .orElseThrow(() -> new NotFoundException("User not found"));

    Long conversationId = resolveConversationId(me.getId(), other.getId());

    if (markSeen) {
      chatMessageRepository.markConversationSeen(conversationId, me.getId(), nowIst());
    }

    List<MessageResponse> messages =
        chatMessageRepository.findConversationMessages(conversationId, page, size, me.getId());

    return new MessagePageResponse(messages, page, size, messages.size() == size);
  }

  @Override
  public List<ConversationResponse> listConversations() {
    markStaleUsersOffline();
    User me = currentUser();
    List<ChatMessageRepository.ConversationSummary> rows =
        chatMessageRepository.findConversationSummaries(me.getId());
    Map<Long, User> userById = loadUsersById(rows);
    return rows.stream().map(row -> toConversationResponse(row, userById)).toList();
  }

  @Override
  public PagedResponse<ConversationResponse> listConversations(
      int page, int size, String searchKey, String sortBy, String sortDir) {
    markStaleUsersOffline();
    User me = currentUser();
    int safePage = Math.max(page, 0);
    int safeSize = Math.max(size, 1);
    String normalizedSearch = searchKey == null ? "" : searchKey.trim().toLowerCase();
    if (normalizedSearch.isEmpty()) {
      List<ChatMessageRepository.ConversationSummary> pageRows =
          chatMessageRepository.findConversationSummaries(me.getId(), safePage, safeSize, "");
      Map<Long, User> userById = loadUsersById(pageRows);
      List<ConversationResponse> content =
          pageRows.stream()
              .map(row -> toConversationResponse(row, userById))
              .filter(row -> row.otherUserName() != null)
              .toList();
      long total = chatMessageRepository.countConversationSummaries(me.getId(), "");
      int totalPages = (int) Math.ceil((double) total / safeSize);
      return new PagedResponse<>(
          content, safePage, safeSize, total, totalPages, safePage + 1 < totalPages, safePage > 0);
    }

    List<ChatMessageRepository.ConversationSummary> rows =
        chatMessageRepository.findConversationSummaries(me.getId());
    Map<Long, User> userById = loadUsersById(rows);

    List<ConversationResponse> filtered =
        rows.stream()
            .map(row -> toConversationResponse(row, userById))
            .filter(row -> row.otherUserName() != null)
            .filter(row -> matchesConversationSearch(row, normalizedSearch))
            .toList();

    int fromIndex = Math.min(safePage * safeSize, filtered.size());
    int toIndex = Math.min(fromIndex + safeSize, filtered.size());
    List<ConversationResponse> content = filtered.subList(fromIndex, toIndex);
    long total = filtered.size();
    int totalPages = (int) Math.ceil((double) total / safeSize);
    return new PagedResponse<>(
        content, safePage, safeSize, total, totalPages, safePage + 1 < totalPages, safePage > 0);
  }

  private Map<Long, User> loadUsersById(List<ChatMessageRepository.ConversationSummary> rows) {
    Set<Long> otherUserIds =
        rows.stream()
            .map(ChatMessageRepository.ConversationSummary::otherUserId)
            .collect(Collectors.toSet());
    if (otherUserIds.isEmpty()) {
      return Map.of();
    }
    return userRepository.findByIdInAndDeletedFalse(otherUserIds).stream()
        .collect(Collectors.toMap(User::getId, u -> u));
  }

  private ConversationResponse toConversationResponse(
      ChatMessageRepository.ConversationSummary row, Map<Long, User> userById) {
    User other = userById.get(row.otherUserId());
    return new ConversationResponse(
        row.conversationId(),
        row.otherUserId(),
        other == null ? null : other.getName(),
        other == null ? null : other.getEmail(),
        other != null && isEffectivelyOnline(other),
        other == null ? null : other.getLastSeenAt(),
        other == null
            ? storageService.getDefaultProfilePictureUrl(null)
            : resolveProfilePictureUrl(other),
        row.messageText(),
        row.sentAt(),
        row.seenAt(),
        row.unreadCount());
  }

  private boolean matchesConversationSearch(ConversationResponse row, String normalizedSearch) {
    if (normalizedSearch.isEmpty()) {
      return true;
    }
    return containsIgnoreCase(row.otherUserName(), normalizedSearch)
        || containsIgnoreCase(row.otherUserEmail(), normalizedSearch)
        || containsIgnoreCase(row.lastMessage(), normalizedSearch);
  }

  private boolean containsIgnoreCase(String value, String needleLower) {
    return value != null && value.toLowerCase().contains(needleLower);
  }

  private String normalizeNullable(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  private String resolveMessageType(
      String requestedType, MultipartFile attachment, boolean encryptedPayloadPresent) {
    String normalizedRequested = normalizeNullable(requestedType);
    if (normalizedRequested != null) {
      return normalizedRequested.toUpperCase();
    }
    if (attachment != null && !attachment.isEmpty()) {
      String contentType = attachment.getContentType();
      if (contentType != null && contentType.toLowerCase().startsWith("audio/")) {
        return "VOICE";
      }
      return "FILE";
    }
    if (encryptedPayloadPresent) {
      return "ENCRYPTED";
    }
    return "TEXT";
  }

  @Override
  public GlobalMessagePageResponse listAllMessages(int page, int size, String searchKey) {
    List<GlobalMessageResponse> rows =
        chatMessageRepository.findGlobalMessages(page, size, searchKey);
    Set<Long> userIds =
        rows.stream()
            .flatMap(r -> java.util.stream.Stream.of(r.senderId(), r.receiverId()))
            .collect(Collectors.toSet());
    Map<Long, User> users =
        userRepository.findByIdInAndDeletedFalse(userIds).stream()
            .collect(Collectors.toMap(User::getId, u -> u));

    List<GlobalMessageResponse> items =
        rows.stream()
            .map(
                r -> {
                  User sender = users.get(r.senderId());
                  User receiver = users.get(r.receiverId());
                  return new GlobalMessageResponse(
                      r.messageId(),
                      r.conversationId(),
                      r.senderId(),
                      sender == null ? null : sender.getName(),
                      r.receiverId(),
                      receiver == null ? null : receiver.getName(),
                      r.messageText(),
                      r.attachmentFileName(),
                      r.sentAt(),
                      r.seenAt());
                })
            .toList();
    return new GlobalMessagePageResponse(items, page, size, items.size() == size);
  }

  @Override
  public void heartbeat() {
    User me = currentUser();
    updatePresence(me, true);
  }

  @Override
  public void markOffline() {
    User me = currentUser();
    updatePresence(me, false);
  }

  @Override
  public void heartbeat(Long userId) {
    User user =
        userRepository
            .findById(userId)
            .filter(u -> !u.isDeleted() && u.isActive())
            .orElseThrow(() -> new NotFoundException("User not found"));
    updatePresence(user, true);
  }

  @Override
  public void markOffline(Long userId) {
    User user =
        userRepository
            .findById(userId)
            .filter(u -> !u.isDeleted() && u.isActive())
            .orElseThrow(() -> new NotFoundException("User not found"));
    updatePresence(user, false);
  }

  @Override
  @Transactional
  public void markConversationSeen(Long viewerId, Long otherUserId) {
    User viewer =
        userRepository
            .findById(viewerId)
            .filter(u -> !u.isDeleted() && u.isActive())
            .orElseThrow(() -> new NotFoundException("Viewer not found"));
    User other =
        userRepository
            .findById(otherUserId)
            .filter(u -> !u.isDeleted() && u.isActive())
            .orElseThrow(() -> new NotFoundException("User not found"));

    Long conversationId = resolveConversationId(viewer.getId(), other.getId());
    chatMessageRepository.markConversationSeen(conversationId, viewer.getId(), nowIst());
  }

  @Override
  public byte[] downloadAttachment(Long messageId) {
    return downloadAttachmentWithMeta(messageId).data();
  }

  @Override
  public ChatAttachment downloadAttachmentWithMeta(Long messageId) {
    User me = currentUser();
    ChatMessageRepository.AttachmentMeta meta =
        chatMessageRepository.findAttachmentByMessageIdForUser(messageId, me.getId());
    if (meta == null || meta.objectKey() == null || meta.objectKey().isBlank()) {
      throw new NotFoundException("Attachment not found");
    }

    byte[] data = storageService.downloadImage(meta.objectKey());
    if (data == null || data.length == 0) {
      throw new NotFoundException("Attachment not found");
    }
    String contentType =
        meta.contentType() != null && !meta.contentType().isBlank()
            ? meta.contentType()
            : MediaContentTypes.detect(data);
    return new ChatAttachment(data, contentType, meta.fileName());
  }

  @Override
  public long unreadCount() {
    User me = currentUser();
    return chatMessageRepository.countUnreadMessagesForReceiver(me.getId());
  }

  @Override
  @Transactional
  public DeleteMessageResponse deleteLastSentMessage(Long otherUserId) {
    User me = currentUser();
    User other =
        userRepository
            .findById(otherUserId)
            .filter(u -> !u.isDeleted() && u.isActive())
            .orElseThrow(() -> new NotFoundException("User not found"));

    Long conversationId = resolveConversationId(me.getId(), other.getId());
    ChatMessageRepository.MessageMeta lastSent =
        chatMessageRepository.findLastSentMessageMeta(conversationId, me.getId());
    if (lastSent == null) {
      throw new NotFoundException("No sent message found to delete");
    }
    String attachmentKeyToDelete =
        chatMessageRepository.findAttachmentKeyByMessageIdForUser(lastSent.messageId(), me.getId());

    LocalDateTime deletableFrom = nowIst().minusHours(24);
    if (lastSent.sentAt() == null || lastSent.sentAt().isBefore(deletableFrom)) {
      throw new BadRequestException("Message can be deleted only within 24 hours of sending");
    }

    LocalDateTime deletedAt = nowIst();
    DeleteMessageResponse deleted =
        chatMessageRepository.deleteLastSentMessage(
            conversationId, me.getId(), deletableFrom, deletedAt);
    if (deleted == null) {
      throw new NotFoundException("No sent message found to delete");
    } else {
      chatMessageRepository.removeAllReactions(deleted.messageId(), otherUserId);
      if (attachmentKeyToDelete != null && !attachmentKeyToDelete.isBlank()) {
        storageService.deleteObject(attachmentKeyToDelete);
      }
    }

    realtimePublisher.publishMessageDeleted(
        deleted.conversationId(), deleted.messageId(), me.getId());
    return deleted;
  }

  @Override
  @Transactional
  public DeleteMessageResponse deleteMessageById(Long messageId) {
    User me = currentUser();
    ChatMessageRepository.MessageMeta meta =
        chatMessageRepository.findMessageMetaForParticipant(messageId, me.getId());
    if (meta == null) {
      throw new NotFoundException("Message not found");
    }
    if (!me.getId().equals(meta.senderId())) {
      throw new BadRequestException("Only sender can delete this message");
    }

    LocalDateTime deletableFrom = nowIst().minusHours(24);
    if (meta.sentAt() == null || meta.sentAt().isBefore(deletableFrom)) {
      throw new BadRequestException("Message can be deleted only within 24 hours of sending");
    }

    String attachmentKeyToDelete =
        chatMessageRepository.findAttachmentKeyByMessageIdForUser(messageId, me.getId());
    LocalDateTime deletedAt = nowIst();
    DeleteMessageResponse deleted =
        chatMessageRepository.deleteMessageById(messageId, me.getId(), deletableFrom, deletedAt);
    if (deleted == null) {
      throw new NotFoundException("Message not found");
    }
    chatMessageRepository.removeAllReactions(deleted.messageId(), me.getId());
    if (attachmentKeyToDelete != null && !attachmentKeyToDelete.isBlank()) {
      storageService.deleteObject(attachmentKeyToDelete);
    }
    realtimePublisher.publishMessageDeleted(
        deleted.conversationId(), deleted.messageId(), me.getId());
    return deleted;
  }

  @Override
  public java.util.List<DeleteMessageResponse> deleteMessagesByIds(
      java.util.List<Long> messageIds) {
    if (messageIds == null || messageIds.isEmpty()) {
      throw new BadRequestException("At least one message id is required");
    }
    return messageIds.stream().distinct().map(this::deleteMessageById).toList();
  }

  @Override
  @Transactional
  public MessageResponse editMessage(Long messageId, EditMessageRequest request) {
    User me = currentUser();
    String text = request.messageText() == null ? "" : request.messageText().trim();
    if (text.isBlank()) {
      throw new BadRequestException("Message text is required");
    }

    ChatMessageRepository.MessageMeta meta =
        chatMessageRepository.findMessageMetaForParticipant(messageId, me.getId());
    if (meta == null) {
      throw new NotFoundException("Message not found");
    }
    if (!me.getId().equals(meta.senderId())) {
      throw new BadRequestException("Only sender can edit this message");
    }

    LocalDateTime editableFrom = nowIst().minusHours(24);
    if (meta.sentAt() == null || meta.sentAt().isBefore(editableFrom)) {
      throw new BadRequestException("Message can be edited only within 24 hours of sending");
    }

    MessageResponse updated =
        chatMessageRepository.updateMessageText(messageId, me.getId(), text, me.getId());
    if (updated == null) {
      throw new NotFoundException("Message not found");
    }

    realtimePublisher.publishMessageEdited(updated, me.getId());
    return updated;
  }

  @Override
  public MessageReactionsResponse listReactions(Long messageId) {
    User me = currentUser();
    ensureCanAccessMessage(me.getId(), messageId);
    return toMessageReactionsResponse(messageId, me.getId());
  }

  @Override
  @Transactional
  public MessageReactionsResponse reactToMessage(Long messageId, MessageReactionRequest request) {
    User me = currentUser();
    ensureCanAccessMessage(me.getId(), messageId);
    String emoji = request.emoji() == null ? "" : request.emoji().trim();
    if (emoji.isBlank()) {
      throw new BadRequestException("Emoji is required");
    }
    chatMessageRepository.addReaction(messageId, me.getId(), emoji, nowIst());
    return toMessageReactionsResponse(messageId, me.getId());
  }

  @Override
  @Transactional
  public MessageReactionsResponse likeMessage(Long messageId, MessageReactionRequest request) {
    User me = currentUser();
    ensureCanAccessMessage(me.getId(), messageId);
    String emoji = request.emoji() == null ? "" : request.emoji().trim();
    if (emoji.isBlank()) {
      throw new BadRequestException("Emoji is required");
    }
    chatMessageRepository.addReaction(messageId, me.getId(), emoji, nowIst());
    return toMessageReactionsResponse(messageId, me.getId());
  }

  @Override
  @Transactional
  public MessageReactionsResponse unlikeMessage(Long messageId, MessageReactionRequest request) {
    User me = currentUser();
    ensureCanAccessMessage(me.getId(), messageId);
    String emoji = request.emoji() == null ? "" : request.emoji().trim();
    if (emoji.isBlank()) {
      throw new BadRequestException("Emoji is required");
    }
    chatMessageRepository.removeReaction(messageId, me.getId(), emoji);
    return toMessageReactionsResponse(messageId, me.getId());
  }

  private void ensureCanAccessMessage(Long userId, Long messageId) {
    if (chatMessageRepository.findMessageMetaForParticipant(messageId, userId) == null) {
      throw new NotFoundException("Message not found");
    }
  }

  private MessageReactionsResponse toMessageReactionsResponse(Long messageId, Long me) {
    List<MessageReactionResponse> reactions =
        chatMessageRepository.findReactions(messageId, me).stream()
            .map(r -> new MessageReactionResponse(r.emoji(), r.count(), r.mine()))
            .toList();
    return new MessageReactionsResponse(messageId, reactions);
  }

  private Long resolveConversationId(Long user1, Long user2) {
    long a = Math.min(user1, user2);
    long b = Math.max(user1, user2);
    Long existing = chatMessageRepository.findConversationId(a, b);
    if (existing != null) {
      return existing;
    }
    return chatMessageRepository.createConversation(a, b, nowIst());
  }

  private LocalDateTime nowIst() {
    return LocalDateTime.now(ZoneId.of(schedulerTimeZone));
  }

  private void updatePresence(User user, boolean online) {
    user.setOnline(online);
    user.setLastSeenAt(nowIst());
    userRepository.save(user);
    realtimePublisher.publishPresence(user.getId(), online, String.valueOf(user.getLastSeenAt()));
  }

  private void ensureCanMessage(Long senderId, Long receiverId) {
    if (circlesOnlyChat && !circleService.areInCircle(senderId, receiverId)) {
      throw new BadRequestException("You can only message users in your circle");
    }
  }

  private User currentUser() {
    var authentication =
        org.springframework.security.core.context.SecurityContextHolder.getContext()
            .getAuthentication();
    if (authentication == null || !authentication.isAuthenticated()) {
      throw new NotFoundException("Authenticated user not found");
    }
    return userRepository
        .findByEmailAndDeletedFalse(authentication.getName())
        .orElseThrow(() -> new NotFoundException("User not found"));
  }

  private void markStaleUsersOffline() {
    userRepository.markStaleUsersOffline(nowIst().minusMinutes(2));
  }

  private boolean isEffectivelyOnline(User user) {
    if (user == null || !user.isOnline() || user.getLastSeenAt() == null) {
      return false;
    }
    return !user.getLastSeenAt().isBefore(nowIst().minusMinutes(2));
  }

  private String resolveProfilePictureUrl(User user) {
    if (user == null
        || user.getProfilePictureUrl() == null
        || user.getProfilePictureUrl().isBlank()) {
      return storageService.getDefaultProfilePictureUrl(user == null ? null : user.getGender());
    }
    return storageService.resolveProfilePictureUrl(user.getProfilePictureUrl());
  }

  private Sort resolveUserSort(String sortBy, String sortDir) {
    String normalizedSortBy =
        switch (sortBy) {
          case "email", "online", "lastSeenAt", "id", "createdAt", "updatedAt", "name" -> sortBy;
          case "userId" -> "id";
          default -> "name";
        };
    return "desc".equalsIgnoreCase(sortDir)
        ? Sort.by(normalizedSortBy).descending()
        : Sort.by(normalizedSortBy).ascending();
  }
}
