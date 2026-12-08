package com.familywishes.service.impl;

import com.familywishes.dto.DashboardDtos.ViolatedUserIpInfo;
import com.familywishes.dto.ReportDtos.ReportExportJobResponse;
import com.familywishes.dto.ReportDtos.ReportExportRequest;
import com.familywishes.dto.ReportDtos.ReportExportStatus;
import com.familywishes.dto.ReportDtos.ReportType;
import com.familywishes.entity.LoginLocationEvent;
import com.familywishes.entity.User;
import com.familywishes.entity.ViolatedUser;
import com.familywishes.exception.BadRequestException;
import com.familywishes.exception.NotFoundException;
import com.familywishes.repository.LoginLocationEventRepository;
import com.familywishes.repository.UserRepository;
import com.familywishes.repository.ViolatedUserRepository;
import com.familywishes.service.GmailEmailService;
import com.familywishes.util.ReportCsvWriter;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/**
 * Builds report CSV files off the request thread. The UI polls a job until it is ready and then
 * downloads it. If generation passes the 30 second deadline the finished file is emailed instead.
 */
@Service
@Slf4j
public class ReportExportService {
  private static final long JOB_RETENTION_MS = 60L * 60L * 1000L;
  private static final int MAX_SEARCH_LENGTH = 100;

  @Value("${reports.export.email-after-ms:30000}")
  private long emailAfterMs = 30_000L;

  @Value("${scheduler.time-zone:Asia/Kolkata}")
  private String schedulerTimeZone = "Asia/Kolkata";

  private final LoginLocationEventRepository loginLocationEventRepository;
  private final ViolatedUserRepository violatedUserRepository;
  private final UserRepository userRepository;
  private final IpInfoService ipInfoService;
  private final GmailEmailService emailService;
  private final TaskExecutor taskExecutor;

  private final Map<String, ReportJob> jobs = new ConcurrentHashMap<>();

  public ReportExportService(
      LoginLocationEventRepository loginLocationEventRepository,
      ViolatedUserRepository violatedUserRepository,
      UserRepository userRepository,
      IpInfoService ipInfoService,
      GmailEmailService emailService,
      @Qualifier("applicationTaskExecutor") TaskExecutor taskExecutor) {
    this.loginLocationEventRepository = loginLocationEventRepository;
    this.violatedUserRepository = violatedUserRepository;
    this.userRepository = userRepository;
    this.ipInfoService = ipInfoService;
    this.emailService = emailService;
    this.taskExecutor = taskExecutor;
  }

  public ReportExportJobResponse start(
      ReportExportRequest request, String requesterEmail, boolean isAdmin) {
    cleanup();
    ReportSpec spec = validate(request, requesterEmail, isAdmin);
    ReportJob job = new ReportJob(UUID.randomUUID().toString(), requesterEmail, spec);
    jobs.put(job.id, job);
    taskExecutor.execute(() -> generate(job));
    return job.response();
  }

  public ReportExportJobResponse status(String jobId, String requesterEmail, boolean isAdmin) {
    cleanup();
    return accessibleJob(jobId, requesterEmail, isAdmin).response();
  }

  public ReportFile download(String jobId, String requesterEmail, boolean isAdmin) {
    cleanup();
    ReportJob job = accessibleJob(jobId, requesterEmail, isAdmin);
    if (job.content == null
        || (job.status != ReportExportStatus.READY && job.status != ReportExportStatus.EMAILED)) {
      throw new BadRequestException("The report is not ready yet");
    }
    return new ReportFile(job.fileName, job.content);
  }

  private ReportJob accessibleJob(String jobId, String requesterEmail, boolean isAdmin) {
    ReportJob job = jobId == null ? null : jobs.get(jobId);
    if (job == null) {
      throw new NotFoundException("Report not found");
    }
    if (!isAdmin && !job.owner.equalsIgnoreCase(requesterEmail)) {
      throw new NotFoundException("Report not found");
    }
    return job;
  }

  private ReportSpec validate(ReportExportRequest request, String requesterEmail, boolean isAdmin) {
    if (request == null || request.reportType() == null) {
      throw new BadRequestException("reportType is required");
    }
    if (request.format() != null && !"csv".equalsIgnoreCase(request.format())) {
      throw new BadRequestException("Only csv reports are supported");
    }
    if (request.reportType() == ReportType.FAILED_LOGINS && !isAdmin) {
      throw new AccessDeniedException("Only admins can export failed logins");
    }

    LocalDate startDate = parseDate(request.startDate(), "startDate");
    LocalDate endDate = parseDate(request.endDate(), "endDate");
    if (endDate.isAfter(LocalDate.now(ZoneId.of(schedulerTimeZone)))) {
      throw new BadRequestException("endDate must not be greater than today");
    }
    if (startDate.isAfter(endDate)) {
      throw new BadRequestException("startDate must be before or equal to endDate");
    }

    String search = request.search() == null ? "" : request.search().trim();
    if (search.length() > MAX_SEARCH_LENGTH) {
      throw new BadRequestException("search must be at most " + MAX_SEARCH_LENGTH + " characters");
    }

    List<Long> userIds = cleanUserIds(request.userIds());
    if (!isAdmin) {
      Long userId =
          userRepository
              .findByEmailAndDeletedFalse(requesterEmail)
              .map(User::getId)
              .orElseThrow(() -> new BadRequestException("Signed-in user was not found"));
      userIds = List.of(userId);
    }

    return new ReportSpec(
        request.reportType(),
        startDate,
        endDate,
        search,
        userIds,
        !Boolean.FALSE.equals(request.includeIpInfo()),
        !Boolean.FALSE.equals(request.emailOnDelay()));
  }

  private LocalDate parseDate(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new BadRequestException(field + " is required");
    }
    try {
      return LocalDate.parse(value);
    } catch (Exception ex) {
      throw new BadRequestException("Invalid date format. Use yyyy-MM-dd for " + field);
    }
  }

  private List<Long> cleanUserIds(List<Long> userIds) {
    if (userIds == null) {
      return null;
    }
    LinkedHashSet<Long> clean = new LinkedHashSet<>();
    for (Long id : userIds) {
      if (id != null && id > 0) {
        clean.add(id);
      }
    }
    return clean.isEmpty() ? null : new ArrayList<>(clean);
  }

  private void generate(ReportJob job) {
    job.startedAt = System.currentTimeMillis();
    job.status = ReportExportStatus.RUNNING;
    try {
      CsvReport report = build(job.spec);
      job.fileName = report.fileName;
      job.content = report.content;
      job.status = ReportExportStatus.READY;

      long elapsed = System.currentTimeMillis() - job.startedAt;
      if (job.spec.emailOnDelay && elapsed >= emailAfterMs) {
        emailService.sendEmailWithCsvAttachment(
            job.owner,
            "Your " + reportLabel(job.spec.type) + " report is ready",
            "<p>Your report <strong>"
                + report.fileName
                + "</strong> is attached.</p><p>It took longer than 30 seconds to generate, so it"
                + " has been emailed to you automatically.</p>",
            report.fileName,
            report.content);
        job.message = "The report took longer than 30 seconds, so it has been emailed to you.";
        job.status = ReportExportStatus.EMAILED;
      }
    } catch (Exception ex) {
      log.error("Report export {} failed", job.id, ex);
      job.message = "The report could not be generated.";
      job.status = ReportExportStatus.FAILED;
    }
  }

  private CsvReport build(ReportSpec spec) {
    return switch (spec.type) {
      case LOGIN_LOCATIONS -> buildLoginLocations(spec);
      case FAILED_LOGINS -> buildFailedLogins(spec);
    };
  }

  private CsvReport buildLoginLocations(ReportSpec spec) {
    LocalDateTime from = spec.startDate.atStartOfDay();
    LocalDateTime to = spec.endDate.plusDays(1).atStartOfDay().minusNanos(1);
    List<LoginLocationEvent> events =
        loginLocationEventRepository.findAllWithUser(spec.userIds, from, to, spec.search);

    List<String> header =
        List.of("User", "Email", "Logged in at", "Location", "IP address", "Latitude", "Longitude");
    List<List<?>> rows = new ArrayList<>();
    for (LoginLocationEvent event : events) {
      User user = event.getUser();
      rows.add(
          Arrays.asList(
              user.getName(),
              ReportCsvWriter.maskEmail(user.getEmail()),
              event.getLoggedInAt(),
              locationOf(event.getLoginLocation()),
              event.getIpAddress(),
              event.getLatitude(),
              event.getLongitude()));
    }

    String fileName = "login-locations_" + spec.startDate + "_to_" + spec.endDate + ".csv";
    return new CsvReport(fileName, ReportCsvWriter.toCsv(header, rows));
  }

  private CsvReport buildFailedLogins(ReportSpec spec) {
    LocalDateTime from = spec.startDate.atStartOfDay();
    LocalDateTime to = spec.endDate.plusDays(1).atStartOfDay().minusNanos(1);
    List<ViolatedUser> users = violatedUserRepository.searchAll(from, to, spec.search);

    List<String> header =
        List.of(
            "Email",
            "Attempted password",
            "Attempted at",
            "IP address",
            "Location",
            "ISP",
            "Flags");
    Map<String, ViolatedUserIpInfo> ipCache = new HashMap<>();
    List<List<?>> rows = new ArrayList<>();
    for (ViolatedUser user : users) {
      ViolatedUserIpInfo ipInfo =
          spec.includeIpInfo ? resolveIpInfo(user.getIpAddress(), ipCache) : null;
      rows.add(
          Arrays.asList(
              ReportCsvWriter.maskEmail(user.getEmail()),
              ReportCsvWriter.maskSecret(user.getPassword()),
              user.getLoggedInAt(),
              user.getIpAddress(),
              locationOf(user, ipInfo),
              ipInfo == null ? "" : ipInfo.isp(),
              flagsOf(ipInfo)));
    }

    String fileName = "failed-logins_" + spec.startDate + "_to_" + spec.endDate + ".csv";
    return new CsvReport(fileName, ReportCsvWriter.toCsv(header, rows));
  }

  private ViolatedUserIpInfo resolveIpInfo(
      String ipAddress, Map<String, ViolatedUserIpInfo> cache) {
    if (ipAddress == null || ipAddress.isBlank()) {
      return null;
    }
    String key = ipAddress.strip();
    return cache.computeIfAbsent(key, ipInfoService::lookup);
  }

  private String locationOf(String storedLocation) {
    return storedLocation == null || storedLocation.isBlank() ? "Unknown" : storedLocation;
  }

  private String locationOf(ViolatedUser user, ViolatedUserIpInfo ipInfo) {
    if (ipInfo != null) {
      String location =
          String.join(
              ", ",
              Arrays.stream(new String[] {ipInfo.city(), ipInfo.regionName(), ipInfo.country()})
                  .filter(value -> value != null && !value.isBlank())
                  .toList());
      if (!location.isBlank()) {
        return location;
      }
    }
    return locationOf(user.getLoginLocation());
  }

  private String flagsOf(ViolatedUserIpInfo ipInfo) {
    if (ipInfo == null) {
      return "";
    }
    List<String> flags = new ArrayList<>();
    if (Boolean.TRUE.equals(ipInfo.proxy())) {
      flags.add("Proxy / VPN");
    }
    if (Boolean.TRUE.equals(ipInfo.hosting())) {
      flags.add("Data centre");
    }
    if (Boolean.TRUE.equals(ipInfo.mobile())) {
      flags.add("Mobile");
    }
    return String.join("; ", flags);
  }

  private String reportLabel(ReportType type) {
    return type == ReportType.LOGIN_LOCATIONS ? "login locations" : "failed logins";
  }

  private void cleanup() {
    long cutoff = System.currentTimeMillis() - JOB_RETENTION_MS;
    jobs.entrySet().removeIf(entry -> entry.getValue().createdAt < cutoff);
  }

  public record ReportFile(String fileName, byte[] content) {}

  private record ReportSpec(
      ReportType type,
      LocalDate startDate,
      LocalDate endDate,
      String search,
      List<Long> userIds,
      boolean includeIpInfo,
      boolean emailOnDelay) {}

  private record CsvReport(String fileName, byte[] content) {}

  private static final class ReportJob {
    private final String id;
    private final String owner;
    private final ReportSpec spec;
    private final long createdAt = System.currentTimeMillis();
    private volatile ReportExportStatus status = ReportExportStatus.PENDING;
    private volatile String fileName;
    private volatile String message;
    private volatile byte[] content;
    private volatile long startedAt;

    private ReportJob(String id, String owner, ReportSpec spec) {
      this.id = id;
      this.owner = owner;
      this.spec = spec;
    }

    private ReportExportJobResponse response() {
      return new ReportExportJobResponse(id, status, fileName, message);
    }
  }
}
