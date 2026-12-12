package me.desair.tus.server.checksum;

import java.io.IOException;
import java.util.Objects;
import me.desair.tus.server.HttpHeader;
import me.desair.tus.server.HttpMethod;
import me.desair.tus.server.checksum.validation.ChecksumAlgorithmValidator;
import me.desair.tus.server.exception.TusException;
import me.desair.tus.server.exception.UploadChecksumMismatchException;
import me.desair.tus.server.upload.UploadInfo;
import me.desair.tus.server.upload.UploadStorageService;
import me.desair.tus.server.util.AbstractRequestHandler;
import me.desair.tus.server.util.TusServletRequest;
import me.desair.tus.server.util.TusServletResponse;
import me.desair.tus.server.util.Utils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/** Request handler that verifies the checksum of the uploaded data. */
public class ChecksumRequestHandler extends AbstractRequestHandler {

  @Override
  public boolean supports(HttpMethod method) {
    return HttpMethod.PATCH.equals(method) || HttpMethod.POST.equals(method);
  }

  @Override
  public void process(
      HttpMethod method,
      TusServletRequest servletRequest,
      TusServletResponse servletResponse,
      UploadStorageService uploadStorageService,
      String ownerKey)
      throws IOException, TusException {

    // Skip per-chunk checksum validation when the stream was intentionally interrupted by lock
    // contention so partial bytes saved before interruption are not rolled back.
    if (servletRequest.isStreamInterrupted()) {
      return;
    }

    String uploadChecksumHeader = servletRequest.getHeader(HttpHeader.UPLOAD_CHECKSUM);

    if (servletRequest.hasCalculatedChecksum() && StringUtils.isNotBlank(uploadChecksumHeader)) {

      // The Upload-Checksum header can be a trailing header which is only present after
      // reading the full content. Therefor we need to revalidate that header here.
      new ChecksumAlgorithmValidator()
          .validate(method, servletRequest, uploadStorageService, ownerKey);

      Utils.ChecksumInfo checksumInfo = Utils.parseUploadChecksumHeader(servletRequest);
      if (checksumInfo != null) {
        String expectedValue = checksumInfo.getValue();
        ChecksumAlgorithm checksumAlgorithm = checksumInfo.getAlgorithm();
        String calculatedValue = servletRequest.getCalculatedChecksum(checksumAlgorithm);

        if (!Strings.CS.equals(expectedValue, calculatedValue)) {
          // Throw an exception if the checksum is invalid. This will also trigger the removal of
          // any bytes that were already saved.
          throw new UploadChecksumMismatchException(
              "Expected checksum "
                  + expectedValue
                  + " but was "
                  + calculatedValue
                  + " with algorithm "
                  + checksumAlgorithm);
        } else {
          UploadInfo uploadInfo =
              uploadStorageService.getUploadInfo(
                  Utils.getUploadUri(servletRequest, servletResponse), ownerKey);
          // Security (CWE-345): Tus 1.0.0 Upload-Checksum verifies only the current request's
          // chunk bytes. Only persist it as the whole-file checksum (which drives cross-upload
          // deduplication) when this single request transferred the complete upload from offset 0;
          // otherwise a crafted final chunk can poison the deduplication index or corrupt
          // multi-chunk uploads.
          if (uploadInfo != null
              && !uploadInfo.isUploadInProgress()
              && Objects.equals(uploadInfo.getOffset(), servletRequest.getBytesRead())) {
            uploadInfo.setChecksum(expectedValue);
            uploadInfo.setChecksumAlgorithm(checksumAlgorithm);
            uploadStorageService.update(uploadInfo);
          }
        }
      }
    }
  }
}
