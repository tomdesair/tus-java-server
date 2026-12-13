package me.desair.tus.server.concatenation.validation;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import me.desair.tus.server.HttpHeader;
import me.desair.tus.server.HttpMethod;
import me.desair.tus.server.RequestValidator;
import me.desair.tus.server.exception.InvalidPartialUploadIdException;
import me.desair.tus.server.exception.MaxUploadLengthExceededException;
import me.desair.tus.server.exception.TusException;
import me.desair.tus.server.upload.UploadInfo;
import me.desair.tus.server.upload.UploadStorageService;
import me.desair.tus.server.upload.UploadType;
import me.desair.tus.server.util.Utils;
import org.apache.commons.lang3.Strings;

/**
 * Validate that the IDs specified in the Upload-Concat header map to existing non-nested uploads
 * whose combined size does not exceed maxUploadSize.
 */
public class PartialUploadsExistValidator implements RequestValidator {

  @Override
  public void validate(
      HttpMethod method,
      HttpServletRequest request,
      UploadStorageService uploadStorageService,
      String ownerKey)
      throws IOException, TusException {

    String uploadConcatValue = request.getHeader(HttpHeader.UPLOAD_CONCAT);

    if (Strings.CI.startsWith(uploadConcatValue, "final")) {
      long maxUploadSize = uploadStorageService.getMaxUploadSize();
      long totalLength = 0L;

      for (String uploadUri : Utils.parseConcatenationIDsFromHeader(uploadConcatValue)) {

        UploadInfo uploadInfo = uploadStorageService.getUploadInfo(uploadUri, ownerKey);
        if (uploadInfo == null) {
          throw new InvalidPartialUploadIdException(
              "The URI "
                  + uploadUri
                  + " in Upload-Concat header does not match an existing upload");
        }
        // Security (CWE-400): Reject nested concatenated uploads to prevent exponential
        // amplification trees (F(n) = final; F(n-1) F(n-1)).
        if (UploadType.CONCATENATED.equals(uploadInfo.getUploadType())) {
          throw new InvalidPartialUploadIdException(
              "The URI " + uploadUri + " in Upload-Concat header cannot reference a final upload");
        }
        // Security (CWE-190/CWE-770): Sum part sizes with overflow protection so concatenation
        // cannot bypass maxUploadSize via multiple or repeated partial uploads.
        long partSize =
            uploadInfo.hasLength()
                ? uploadInfo.getLength()
                : Math.max(0L, uploadInfo.getOffset() != null ? uploadInfo.getOffset() : 0L);
        if (partSize > Long.MAX_VALUE - totalLength
            || (maxUploadSize > 0 && partSize > maxUploadSize - totalLength)) {
          throw new MaxUploadLengthExceededException(
              "The concatenated upload length exceeds the maximum allowed size of "
                  + maxUploadSize);
        }
        totalLength += partSize;
      }
    }
  }

  @Override
  public boolean supports(HttpMethod method) {
    return HttpMethod.POST.equals(method);
  }
}
