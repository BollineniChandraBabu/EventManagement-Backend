package com.familywishes.controller;

import com.familywishes.dto.ReportDtos.ReportExportJobResponse;
import com.familywishes.dto.ReportDtos.ReportExportRequest;
import com.familywishes.service.impl.ReportExportService;
import com.familywishes.service.impl.ReportExportService.ReportFile;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reports/export")
@RequiredArgsConstructor
public class ReportExportController {
  private static final String ROLE_ADMIN = "ROLE_ADMIN";

  private final ReportExportService reportExportService;

  @PostMapping
  public ReportExportJobResponse start(
      @RequestBody ReportExportRequest request, Authentication authentication) {
    return reportExportService.start(request, authentication.getName(), isAdmin(authentication));
  }

  @GetMapping("/{jobId}")
  public ReportExportJobResponse status(@PathVariable String jobId, Authentication authentication) {
    return reportExportService.status(jobId, authentication.getName(), isAdmin(authentication));
  }

  @GetMapping("/{jobId}/download")
  public ResponseEntity<byte[]> download(
      @PathVariable String jobId, Authentication authentication) {
    ReportFile report =
        reportExportService.download(jobId, authentication.getName(), isAdmin(authentication));
    return ResponseEntity.ok()
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(report.fileName()).build().toString())
        .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
        .body(report.content());
  }

  private boolean isAdmin(Authentication authentication) {
    return authentication.getAuthorities().stream()
        .map(GrantedAuthority::getAuthority)
        .anyMatch(ROLE_ADMIN::equals);
  }
}
