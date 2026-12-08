package com.familywishes.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.familywishes.dto.ReportDtos.ReportExportJobResponse;
import com.familywishes.dto.ReportDtos.ReportExportRequest;
import com.familywishes.dto.ReportDtos.ReportExportStatus;
import com.familywishes.dto.ReportDtos.ReportType;
import com.familywishes.entity.LoginLocationEvent;
import com.familywishes.entity.User;
import com.familywishes.entity.ViolatedUser;
import com.familywishes.exception.NotFoundException;
import com.familywishes.repository.LoginLocationEventRepository;
import com.familywishes.repository.UserRepository;
import com.familywishes.repository.ViolatedUserRepository;
import com.familywishes.service.GmailEmailService;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class ReportExportServiceTest {
  @Mock private LoginLocationEventRepository loginLocationEventRepository;
  @Mock private ViolatedUserRepository violatedUserRepository;
  @Mock private UserRepository userRepository;
  @Mock private IpInfoService ipInfoService;
  @Mock private GmailEmailService emailService;

  private ReportExportService service;

  @BeforeEach
  void setUp() {
    service =
        new ReportExportService(
            loginLocationEventRepository,
            violatedUserRepository,
            userRepository,
            ipInfoService,
            emailService,
            Runnable::run);
  }

  @Test
  void buildsLoginLocationCsvWithMaskedEmail() {
    User user = User.builder().id(1L).name("Alice").email("alice@example.com").build();
    LoginLocationEvent event =
        LoginLocationEvent.builder()
            .user(user)
            .loginLocation("Hyderabad")
            .loggedInAt(LocalDateTime.of(2026, 1, 2, 10, 30))
            .ipAddress("1.2.3.4")
            .latitude(17.385)
            .longitude(78.4867)
            .build();
    when(loginLocationEventRepository.findAllWithUser(isNull(), any(), any(), eq("")))
        .thenReturn(List.of(event));

    ReportExportJobResponse job =
        service.start(request(ReportType.LOGIN_LOCATIONS, true), "admin@example.com", true);

    assertEquals(ReportExportStatus.READY, job.status());
    String csv =
        new String(
            service.download(job.jobId(), "admin@example.com", true).content(),
            StandardCharsets.UTF_8);
    assertTrue(csv.contains("User,Email,Logged in at,Location,IP address,Latitude,Longitude"));
    assertTrue(csv.contains("Alice,alic****@example.com"));
    assertTrue(csv.contains("Hyderabad"));
    verifyNoInteractions(emailService);
  }

  @Test
  void scopesLoginLocationsToTheSignedInUserForNonAdmins() {
    User user = User.builder().id(7L).name("Alice").email("alice@example.com").build();
    when(userRepository.findByEmailAndDeletedFalse("alice@example.com"))
        .thenReturn(Optional.of(user));
    when(loginLocationEventRepository.findAllWithUser(eq(List.of(7L)), any(), any(), eq("")))
        .thenReturn(List.of());

    service.start(request(ReportType.LOGIN_LOCATIONS, true), "alice@example.com", false);

    verify(loginLocationEventRepository).findAllWithUser(eq(List.of(7L)), any(), any(), eq(""));
  }

  @Test
  void buildsFailedLoginCsvWithMaskedPassword() {
    ViolatedUser user =
        new ViolatedUser(
            null,
            "bob@example.com",
            "secret",
            "Delhi",
            LocalDateTime.of(2026, 1, 3, 9, 15),
            null,
            null,
            null);
    when(violatedUserRepository.searchAll(any(), any(), eq(""))).thenReturn(List.of(user));

    ReportExportJobResponse job =
        service.start(request(ReportType.FAILED_LOGINS, true), "admin@example.com", true);

    assertEquals(ReportExportStatus.READY, job.status());
    String csv =
        new String(
            service.download(job.jobId(), "admin@example.com", true).content(),
            StandardCharsets.UTF_8);
    assertTrue(csv.contains("bob****@example.com"));
    assertTrue(csv.contains("\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022"));
    assertTrue(csv.contains("Delhi"));
    verifyNoInteractions(ipInfoService);
  }

  @Test
  void refusesFailedLoginExportsForNonAdmins() {
    assertThrows(
        AccessDeniedException.class,
        () -> service.start(request(ReportType.FAILED_LOGINS, true), "bob@example.com", false));
  }

  @Test
  void emailsTheFinishedReportAfterTheDeadline() {
    ReflectionTestUtils.setField(service, "emailAfterMs", 0L);
    when(loginLocationEventRepository.findAllWithUser(isNull(), any(), any(), eq("")))
        .thenReturn(List.of());

    ReportExportJobResponse job =
        service.start(request(ReportType.LOGIN_LOCATIONS, true), "admin@example.com", true);

    assertEquals(ReportExportStatus.EMAILED, job.status());
    verify(emailService)
        .sendEmailWithCsvAttachment(
            eq("admin@example.com"),
            anyString(),
            anyString(),
            eq("login-locations_2026-01-01_to_2026-01-31.csv"),
            any(byte[].class));
  }

  @Test
  void keepsTheFileDownloadableWhenEmailOnDelayIsOff() {
    ReflectionTestUtils.setField(service, "emailAfterMs", 0L);
    when(loginLocationEventRepository.findAllWithUser(isNull(), any(), any(), eq("")))
        .thenReturn(List.of());

    ReportExportJobResponse job =
        service.start(request(ReportType.LOGIN_LOCATIONS, false), "admin@example.com", true);

    assertEquals(ReportExportStatus.READY, job.status());
    verifyNoInteractions(emailService);
  }

  @Test
  void hidesJobsFromOtherUsers() {
    when(loginLocationEventRepository.findAllWithUser(isNull(), any(), any(), eq("")))
        .thenReturn(List.of());
    ReportExportJobResponse job =
        service.start(request(ReportType.LOGIN_LOCATIONS, true), "admin@example.com", true);

    assertThrows(
        NotFoundException.class, () -> service.status(job.jobId(), "someone@example.com", false));
  }

  private ReportExportRequest request(ReportType type, boolean emailOnDelay) {
    return new ReportExportRequest(
        type, "csv", "2026-01-01", "2026-01-31", "", null, true, emailOnDelay);
  }
}
