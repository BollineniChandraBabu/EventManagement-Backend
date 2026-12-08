package com.familywishes.dto;

import java.util.List;

public class ReportDtos {
  public enum ReportType {
    LOGIN_LOCATIONS,
    FAILED_LOGINS
  }

  public enum ReportExportStatus {
    PENDING,
    RUNNING,
    READY,
    EMAILED,
    FAILED
  }

  public record ReportExportRequest(
      ReportType reportType,
      String format,
      String startDate,
      String endDate,
      String search,
      List<Long> userIds,
      Boolean includeIpInfo,
      Boolean emailOnDelay) {}

  public record ReportExportJobResponse(
      String jobId, ReportExportStatus status, String fileName, String message) {}
}
