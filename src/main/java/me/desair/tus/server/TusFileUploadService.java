package me.desair.tus.server;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.Closeable;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import me.desair.tus.server.checksum.ChecksumExtension;
import me.desair.tus.server.concatenation.ConcatenationExtension;
import me.desair.tus.server.core.CoreProtocol;
import me.desair.tus.server.cors.CorsExtension;
import me.desair.tus.server.creation.CreationExtension;
import me.desair.tus.server.creationwithupload.CreationWithUploadExtension;
import me.desair.tus.server.digest.HttpDigestsExtension;
import me.desair.tus.server.download.DownloadExtension;
import me.desair.tus.server.exception.TusException;
import me.desair.tus.server.exception.UploadNotFoundException;
import me.desair.tus.server.expiration.ExpirationExtension;
import me.desair.tus.server.rufh.ResumableUploadsForHttpProtocol;
import me.desair.tus.server.rufh.util.RufhInterimResponseUtil;
import me.desair.tus.server.termination.TerminationExtension;
import me.desair.tus.server.upload.UploadId;
import me.desair.tus.server.upload.UploadIdFactory;
import me.desair.tus.server.upload.UploadInfo;
import me.desair.tus.server.upload.UploadLock;
import me.desair.tus.server.upload.UploadLockingService;
import me.desair.tus.server.upload.UploadStorageService;
import me.desair.tus.server.upload.UploadType;
import me.desair.tus.server.upload.UuidUploadIdFactory;
import me.desair.tus.server.upload.cache.ThreadLocalCachedStorageAndLockingService;
import me.desair.tus.server.upload.disk.DiskStorageService;
import me.desair.tus.server.upload.disk.LeaseFileLockingService;
import me.desair.tus.server.util.TusServletRequest;
import me.desair.tus.server.util.TusServletResponse;
import me.desair.tus.server.util.Utils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.Validate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Helper class that implements the server side tus v1.0.0 upload protocol and the official IETF
 * Resumable Uploads for HTTP (RUFH) specification.
 */
public class TusFileUploadService implements Closeable {

  public static final String TUS_API_VERSION = "1.0.0";

  private static final Logger log = LoggerFactory.getLogger(TusFileUploadService.class);

  public static final Duration DEFAULT_LOCK_WAIT_TIMEOUT = Duration.ofSeconds(60);
  public static final long LOCK_RETRY_INTERVAL_MS = 200L;
  public static final int DEFAULT_MAX_LOCK_RETRIES =
      (int) (DEFAULT_LOCK_WAIT_TIMEOUT.toMillis() / LOCK_RETRY_INTERVAL_MS);

  private UploadStorageService uploadStorageService;
  private UploadLockingService uploadLockingService;
  private UploadIdFactory idFactory = new UuidUploadIdFactory();
  private final LinkedHashMap<String, TusExtension> enabledFeatures = new LinkedHashMap<>();
  private final Set<HttpMethod> supportedHttpMethods = EnumSet.noneOf(HttpMethod.class);
  private boolean isThreadLocalCacheEnabled = false;
  private Long configuredMaxAppendSize = null;
  private boolean isChunkedTransferDecodingEnabled = false;
  private ProtocolVersion supportedProtocolVersion = ProtocolVersion.AUTO;
  private Duration lockWaitTimeout = DEFAULT_LOCK_WAIT_TIMEOUT;
  private int maxLockRetries = DEFAULT_MAX_LOCK_RETRIES;
  private final List<UploadCompletionListener> uploadCompletionListeners =
      new CopyOnWriteArrayList<>();

  /** Constructor. */
  public TusFileUploadService() {
    String storagePath = FileUtils.getTempDirectoryPath() + File.separator + "tus";
    this.uploadStorageService = new DiskStorageService(idFactory, storagePath);
    this.uploadLockingService = new LeaseFileLockingService(idFactory, storagePath);
    this.uploadStorageService.setDrainTimeout(calculateDrainTimeout(DEFAULT_LOCK_WAIT_TIMEOUT));
    initFeatures();
  }

  private static Duration calculateDrainTimeout(Duration timeout) {
    return timeout.minus(Duration.ofSeconds(5));
  }

  private static int calculateMaxLockRetries(Duration timeout) {
    return (int) (timeout.toMillis() / LOCK_RETRY_INTERVAL_MS);
  }

  protected void initFeatures() {
    // The order of the features is important: ExpirationExtension must run before ChecksumExtension
    // and HttpDigestsExtension so that upload expiration timestamps are already refreshed when
    // deduplication triggers on upload completion.
    addTusExtension(new CoreProtocol());
    CreationExtension creationExtension = new CreationExtension();
    addTusExtension(creationExtension);
    addTusExtension(new CreationWithUploadExtension(creationExtension));
    addTusExtension(new ResumableUploadsForHttpProtocol());
    addTusExtension(new ExpirationExtension());
    addTusExtension(new ChecksumExtension());
    addTusExtension(new HttpDigestsExtension());
    addTusExtension(new TerminationExtension());
    addTusExtension(new ConcatenationExtension());
    addTusExtension(new CorsExtension());
  }

  /**
   * Register a callback listener that is invoked when an upload successfully reaches completion.
   *
   * @param listener The completion listener to register
   * @return The current service
   */
  public TusFileUploadService withUploadCompletionListener(UploadCompletionListener listener) {
    return addUploadCompletionListener(listener);
  }

  /**
   * Add a callback listener that is invoked when an upload successfully reaches completion.
   *
   * @param listener The completion listener to add
   * @return The current service
   */
  public TusFileUploadService addUploadCompletionListener(UploadCompletionListener listener) {
    if (listener != null) {
      this.uploadCompletionListeners.add(listener);
    }
    return this;
  }

  /**
   * Configure the supported protocol version(s) for this service.
   *
   * @param supportedProtocolVersion ProtocolVersion setting (TUS_1_0_0, RUFH, or AUTO)
   * @return The current service
   */
  public TusFileUploadService withSupportedProtocolVersions(
      ProtocolVersion supportedProtocolVersion) {
    if (supportedProtocolVersion != null) {
      this.supportedProtocolVersion = supportedProtocolVersion;
    }
    return this;
  }

  /**
   * Generates the raw HTTP 104 interim response frame string for an incoming upload creation
   * request under the IETF Resumable Uploads protocol (RUFH).
   *
   * @param servletRequest The incoming {@link HttpServletRequest}
   * @param ownerKey The owner key identifier for the upload
   * @return The raw HTTP 104 interim response string if applicable, or null if not applicable or if
   *     preliminary validation fails
   */
  public String getRawInterimResponse(HttpServletRequest servletRequest, String ownerKey) {
    if (servletRequest == null) {
      return null;
    }
    HttpMethod method =
        HttpMethod.getMethodIfSupported(servletRequest, EnumSet.allOf(HttpMethod.class));
    if (method == null) {
      return null;
    }

    ProtocolVersion version = detectProtocolVersion(servletRequest);
    try {
      validateRequest(method, servletRequest, ownerKey, version);
    } catch (Exception e) {
      log.debug("Validation failed before generating interim response: {}", e.getMessage());
      // If preliminary validation fails (e.g. invalid metadata, path traversal, or upload length
      // exceeding maxUploadSize), return null so that no 104 interim response is emitted and no
      // phantom upload is pre-created on storage. The request will proceed down the normal servlet
      // container pipeline to process(), where the main validation pipeline will catch the error
      // and generate the formal error response (e.g. RFC 7807 problem details or Tus error
      // response).
      return null;
    }

    if (version == ProtocolVersion.RUFH) {
      return RufhInterimResponseUtil.getRawInterimResponse(
          servletRequest, uploadStorageService, ownerKey);
    }

    // Protocol versions other than RUFH (such as Tus 1.0.0) do not define HTTP 104 interim
    // responses.
    // Return null so the request proceeds to normal servlet processing where process() handles it.
    return null;
  }

  /**
   * Get the configured protocol version setting.
   *
   * @return Current ProtocolVersion configuration
   */
  public ProtocolVersion getSupportedProtocolVersion() {
    return supportedProtocolVersion;
  }

  /**
   * Set the URI or absolute URL under which the main tus upload endpoint is hosted. This can be a
   * relative path (for example <code>/files/upload</code>) or an absolute URL (for example <code>
   * https://upload.example.com/files/upload</code>). When an absolute URL is provided, the Location
   * header in creation responses will contain the full URL. Optionally, this URI may contain regex
   * parameters in order to support endpoints that contain URL parameters, for example <code>
   * /users/[0-9]+/files/upload</code> or <code>https://upload.example.com/users/[0-9]+/files/upload
   * </code>.
   *
   * @param uploadUri The URI or URL of the main tus upload endpoint
   * @return The current service
   */
  public TusFileUploadService withUploadUri(String uploadUri) {
    this.idFactory.setUploadUri(uploadUri);
    return this;
  }

  /**
   * Specify the maximum number of bytes that can be uploaded per upload. If you don't call this
   * method, the maximum number of bytes is Long.MAX_VALUE.
   *
   * @param maxUploadSize The maximum upload length that is allowed
   * @return The current service
   */
  public TusFileUploadService withMaxUploadSize(Long maxUploadSize) {
    Validate.exclusiveBetween(
        0, Long.MAX_VALUE, maxUploadSize, "The max upload size must be bigger than 0");
    this.uploadStorageService.setMaxUploadSize(maxUploadSize);
    return this;
  }

  /**
   * Set the maximum size allowed for an individual upload append (PATCH) request in IETF Resumable
   * Uploads.
   *
   * @param maxAppendSize The maximum append size limit in bytes
   * @return The current service
   */
  public TusFileUploadService withMaxAppendSize(Long maxAppendSize) {
    if (maxAppendSize != null) {
      Validate.exclusiveBetween(
          0, Long.MAX_VALUE, maxAppendSize, "The max append size must be bigger than 0");
    }
    this.configuredMaxAppendSize = maxAppendSize;
    this.uploadStorageService.setMaxAppendSize(maxAppendSize);
    return this;
  }

  /**
   * Set the minimum size allowed for an individual upload append or creation request in IETF
   * Resumable Uploads.
   *
   * @param minAppendSize The minimum append size limit in bytes, or null for no limit
   * @return The current service
   */
  public TusFileUploadService withMinAppendSize(Long minAppendSize) {
    if (minAppendSize != null) {
      Validate.exclusiveBetween(
          0, Long.MAX_VALUE, minAppendSize, "The min append size must be bigger than 0");
    }
    this.uploadStorageService.setMinAppendSize(minAppendSize);
    return this;
  }

  /**
   * Set the minimum total upload representation size limit in bytes for creation requests in IETF
   * Resumable Uploads.
   *
   * @param minSize The minimum total upload size limit in bytes, or null for no limit
   * @return The current service
   */
  public TusFileUploadService withMinSize(Long minSize) {
    if (minSize != null) {
      Validate.exclusiveBetween(0, Long.MAX_VALUE, minSize, "The min size must be bigger than 0");
    }
    this.uploadStorageService.setMinSize(minSize);
    return this;
  }

  /**
   * Set the maximum number of worker threads used for asynchronous background chunk uploading in
   * cloud storage backends (S3, Azure). Defaults to 10.
   *
   * @param cloudUploadThreadPoolSize Number of worker threads (must be > 0)
   * @return The current service
   */
  public TusFileUploadService withCloudUploadThreadPoolSize(int cloudUploadThreadPoolSize) {
    Validate.isTrue(
        cloudUploadThreadPoolSize > 0, "The cloud upload thread pool size must be greater than 0");
    this.uploadStorageService.setCloudUploadThreadPoolSize(cloudUploadThreadPoolSize);
    return this;
  }

  /**
   * Provide a custom {@link UploadIdFactory} implementation that should be used to generate
   * identifiers for the different uploads. Example implementation are {@link
   * me.desair.tus.server.upload.UuidUploadIdFactory} and {@link
   * me.desair.tus.server.upload.TimeBasedUploadIdFactory}.
   *
   * @param uploadIdFactory The custom {@link UploadIdFactory} implementation
   * @return The current service
   */
  public TusFileUploadService withUploadIdFactory(UploadIdFactory uploadIdFactory) {
    Objects.requireNonNull(uploadIdFactory, "The UploadIdFactory cannot be null");
    String previousUploadUri = this.idFactory.getUploadUri();
    this.idFactory = uploadIdFactory;
    this.idFactory.setUploadUri(previousUploadUri);
    this.uploadStorageService.setIdFactory(this.idFactory);
    this.uploadLockingService.setIdFactory(this.idFactory);
    return this;
  }

  /**
   * Provide a custom {@link UploadStorageService} implementation that should be used to store
   * uploaded bytes and metadata ({@link UploadInfo}).
   *
   * @param uploadStorageService The custom {@link UploadStorageService} implementation
   * @return The current service
   */
  public TusFileUploadService withUploadStorageService(UploadStorageService uploadStorageService) {
    Objects.requireNonNull(uploadStorageService, "The UploadStorageService cannot be null");
    // Unwrap any active ThreadLocal cache wrapper so configuration copies between concrete
    // delegates and double-wrapping is prevented.
    UploadStorageService previousStorage = unwrapStorageService(this.uploadStorageService);
    UploadLockingService rawLocking = unwrapLockingService(this.uploadLockingService);
    UploadStorageService targetStorage = unwrapStorageService(uploadStorageService);

    // Copy over previous configuration, preserving backend-specific maxAppendSize defaults
    // (such as Azure's 400 GiB limit) unless withMaxAppendSize() was explicitly configured.
    targetStorage.setMaxUploadSize(previousStorage.getMaxUploadSize());
    if (this.configuredMaxAppendSize != null) {
      targetStorage.setMaxAppendSize(this.configuredMaxAppendSize);
    }
    targetStorage.setMinAppendSize(previousStorage.getMinAppendSize());
    targetStorage.setMinSize(previousStorage.getMinSize());
    targetStorage.setCloudUploadThreadPoolSize(previousStorage.getCloudUploadThreadPoolSize());
    targetStorage.setUploadExpirationPeriod(previousStorage.getUploadExpirationPeriod());
    targetStorage.setUploadDeduplicationEnabled(previousStorage.isUploadDeduplicationEnabled());
    targetStorage.setJsonSerializationEnabled(previousStorage.isJsonSerializationEnabled());
    targetStorage.setDrainTimeout(previousStorage.getDrainTimeout());
    // Call setIdFactory on the caller-provided reference so external cache wrappers wired elsewhere
    // (such as VirtualConcatenationService) also receive idFactory before unwrapping.
    uploadStorageService.setIdFactory(this.idFactory);
    targetStorage.setUploadLockingService(rawLocking);

    if (previousStorage != targetStorage) {
      closeQuietly(previousStorage);
    }

    // Update the upload storage service and re-wrap cache if enabled
    this.uploadStorageService = targetStorage;
    this.uploadLockingService = rawLocking;
    prepareCacheIfEnabled();
    return this;
  }

  /**
   * Instruct the upload service to use JSON serialization for upload metadata ({@link UploadInfo})
   * instead of default Java object serialization.
   *
   * @return The current service
   */
  public TusFileUploadService withJsonSerialization() {
    return withJsonSerialization(true);
  }

  /**
   * Enable or disable JSON serialization for upload metadata ({@link UploadInfo}).
   *
   * @param enabled True to enable JSON serialization, false otherwise
   * @return The current service
   */
  public TusFileUploadService withJsonSerialization(boolean enabled) {
    this.uploadStorageService.setJsonSerializationEnabled(enabled);
    return this;
  }

  /**
   * Get the current {@link UploadStorageService} configured on this service.
   *
   * @return The current {@link UploadStorageService}
   */
  public UploadStorageService getUploadStorageService() {
    return this.uploadStorageService;
  }

  /**
   * Provide a custom {@link UploadLockingService} implementation that should be used when
   * processing uploads. The upload locking service is responsible for locking an upload that is
   * being processed so that it cannot be corrupted by simultaneous or delayed requests.
   *
   * @param uploadLockingService The {@link UploadLockingService} implementation to use
   * @return The current service
   */
  public TusFileUploadService withUploadLockingService(UploadLockingService uploadLockingService) {
    Objects.requireNonNull(uploadLockingService, "The UploadLockingService cannot be null");
    UploadLockingService previousLocking = unwrapLockingService(this.uploadLockingService);
    UploadStorageService rawStorage = unwrapStorageService(this.uploadStorageService);
    UploadLockingService targetLocking = unwrapLockingService(uploadLockingService);

    // Preserve idFactory on both any caller-provided cache wrapper and the underlying delegate.
    uploadLockingService.setIdFactory(this.idFactory);
    if (rawStorage != null) {
      rawStorage.setUploadLockingService(targetLocking);
    }
    if (previousLocking != null && previousLocking != targetLocking) {
      closeQuietly(previousLocking);
    }

    // Update the upload locking service and re-wrap cache if enabled
    this.uploadStorageService = rawStorage;
    this.uploadLockingService = targetLocking;
    prepareCacheIfEnabled();
    return this;
  }

  /**
   * Specify the maximum duration a request will wait to acquire an upload lock held by another
   * in-flight request before failing with an {@link
   * me.desair.tus.server.exception.UploadAlreadyLockedException} during lock wait and contention
   * resolution (e.g. for HEAD or DELETE requests).
   *
   * <p>Configuring this setting automatically derives:
   *
   * <ul>
   *   <li>The background cloud upload chunk drain timeout for cloud storage backends (S3, Azure),
   *       set to {@code lockWaitTimeout - 5 seconds}.
   *   <li>The maximum number of lock acquisition retries (polling every {@value
   *       #LOCK_RETRY_INTERVAL_MS}ms).
   * </ul>
   *
   * <p>The timeout must be greater than 5 seconds to provide a positive drain window for in-flight
   * chunks. Default is 60 seconds (yielding a 55-second drain timeout and 300 retries).
   *
   * @param lockWaitTimeout The maximum duration to wait for an upload lock (must be &gt; 5 seconds)
   * @return The current service
   */
  public TusFileUploadService withLockWaitTimeout(Duration lockWaitTimeout) {
    Validate.notNull(lockWaitTimeout, "The lock wait timeout cannot be null");
    Validate.isTrue(
        lockWaitTimeout.toMillis() > 5000L, "The lock wait timeout must be greater than 5 seconds");
    this.lockWaitTimeout = lockWaitTimeout;
    this.maxLockRetries = calculateMaxLockRetries(lockWaitTimeout);
    this.uploadStorageService.setDrainTimeout(calculateDrainTimeout(lockWaitTimeout));
    return this;
  }

  /**
   * Get the maximum duration a request will wait to acquire an upload lock.
   *
   * @return The current lock wait timeout
   */
  public Duration getLockWaitTimeout() {
    return lockWaitTimeout;
  }

  /**
   * Get the maximum number of lock acquisition retries, derived from {@link #getLockWaitTimeout()}.
   *
   * @return The maximum number of lock acquisition retries
   */
  public int getMaxLockRetries() {
    return maxLockRetries;
  }

  /**
   * If you're using the default file system-based storage service, you can use this method to
   * specify the path where to store the uploaded bytes and upload information.
   *
   * @param storagePath The file system path where uploads can be stored (temporarily)
   * @return The current service
   */
  public TusFileUploadService withStoragePath(String storagePath) {
    Validate.notBlank(storagePath, "The storage path cannot be blank");
    withUploadStorageService(new DiskStorageService(storagePath));
    withUploadLockingService(new LeaseFileLockingService(storagePath));
    return this;
  }

  /**
   * Enable or disable a thread-local based cache of upload data. This can reduce the load on the
   * storage backends. By default this cache is disabled.
   *
   * @param isEnabled True if the cache should be enabled, false otherwise
   * @return The current service
   */
  public TusFileUploadService withThreadLocalCache(boolean isEnabled) {
    this.isThreadLocalCacheEnabled = isEnabled;
    prepareCacheIfEnabled();
    return this;
  }

  /**
   * Instruct this service to (not) decode any requests with Transfer-Encoding value "chunked". Use
   * this method in case the web container in which this service is running does not decode chunked
   * transfers itself. By default, chunked decoding is disabled.
   *
   * @param isEnabled True if chunked requests should be decoded, false otherwise.
   * @return The current service
   */
  public TusFileUploadService withChunkedTransferDecoding(boolean isEnabled) {
    isChunkedTransferDecodingEnabled = isEnabled;
    return this;
  }

  /**
   * You can set the number of milliseconds after which an upload is considered as expired and
   * available for cleanup.
   *
   * @param expirationPeriod The number of milliseconds after which an upload expires and can be
   *     removed
   * @return The current service
   */
  public TusFileUploadService withUploadExpirationPeriod(Long expirationPeriod) {
    uploadStorageService.setUploadExpirationPeriod(expirationPeriod);
    return this;
  }

  /**
   * Enable the unofficial `download` extension that also allows you to download uploaded bytes. By
   * default this feature is disabled.
   *
   * @return The current service
   */
  public TusFileUploadService withDownloadFeature() {
    addTusExtension(new DownloadExtension());
    return this;
  }

  /**
   * Enable or disable duplicate file processing based on checksum hash.
   *
   * @param isEnabled True if duplicate file processing should be enabled, false otherwise
   * @return The current service
   */
  public TusFileUploadService withUploadDeduplication(boolean isEnabled) {
    this.uploadStorageService.setUploadDeduplicationEnabled(isEnabled);
    return this;
  }

  /**
   * Add a custom (application-specific) extension that implements the {@link
   * me.desair.tus.server.TusExtension} interface. For example you can add your own extension that
   * checks authentication and authorization policies within your application for the user doing the
   * upload.
   *
   * @param feature The custom extension implementation
   * @return The current service
   */
  public TusFileUploadService addTusExtension(TusExtension feature) {
    Objects.requireNonNull(feature, "A custom feature cannot be null");
    enabledFeatures.put(feature.getName(), feature);
    updateSupportedHttpMethods();
    return this;
  }

  /**
   * Disable the TusExtension for which the getName() method matches the provided string. The
   * default extensions have names "creation", "checksum", "expiration", "concatenation",
   * "termination" and "download". You cannot disable the "core" feature.
   *
   * @param extensionName The name of the extension to disable
   * @return The current service
   */
  public TusFileUploadService disableTusExtension(String extensionName) {
    Objects.requireNonNull(extensionName, "The extension name cannot be null");
    Validate.isTrue(
        !Strings.CS.equals("core", extensionName), "The core protocol cannot be disabled");

    enabledFeatures.remove(extensionName);
    updateSupportedHttpMethods();

    if (Strings.CS.equals("creation-with-upload", extensionName)) {
      TusExtension creation = enabledFeatures.get("creation");
      if (creation instanceof CreationExtension) {
        ((CreationExtension) creation).setCreationWithUploadEnabled(false);
      }
    }

    return this;
  }

  /**
   * Get all HTTP methods that are supported by this TusUploadService based on the enabled and/or
   * disabled tus extensions.
   *
   * @return The set of enabled HTTP methods
   */
  public Set<HttpMethod> getSupportedHttpMethods() {
    return EnumSet.copyOf(supportedHttpMethods);
  }

  /**
   * Get the set of enabled Tus extensions.
   *
   * @return The set of active extensions
   */
  public Set<String> getEnabledFeatures() {
    return new LinkedHashSet<>(enabledFeatures.keySet());
  }

  /**
   * Process a tus upload request. Use this method to process any request made to the main and sub
   * tus upload endpoints. This corresponds to the path specified in the withUploadUri() method and
   * any sub-path of that URI.
   *
   * @param servletRequest The {@link HttpServletRequest} of the request
   * @param servletResponse The {@link HttpServletResponse} of the request
   * @return The processed {@link UploadInfo} or null if no upload was involved or an error occurred
   * @throws IOException When saving bytes or information of this requests fails
   */
  public UploadInfo process(HttpServletRequest servletRequest, HttpServletResponse servletResponse)
      throws IOException {
    return process(servletRequest, servletResponse, null);
  }

  /**
   * Process a tus upload request that belongs to a specific owner. Use this method to process any
   * request made to the main and sub tus upload endpoints. This corresponds to the path specified
   * in the withUploadUri() method and any sub-path of that URI.
   *
   * @param servletRequest The {@link HttpServletRequest} of the request
   * @param servletResponse The {@link HttpServletResponse} of the request
   * @param ownerKey A unique identifier of the owner (group) of this upload
   * @return The processed {@link UploadInfo} or null if no upload was involved or an error occurred
   * @throws IOException When saving bytes or information of this requests fails
   */
  public UploadInfo process(
      HttpServletRequest servletRequest, HttpServletResponse servletResponse, String ownerKey)
      throws IOException {
    Objects.requireNonNull(servletRequest, "The HTTP Servlet request cannot be null");
    Objects.requireNonNull(servletResponse, "The HTTP Servlet response cannot be null");

    HttpMethod method = HttpMethod.getMethodIfSupported(servletRequest, supportedHttpMethods);

    log.debug(
        "Processing request with method {} and URL {}", method, servletRequest.getRequestURL());

    TusServletRequest request =
        new TusServletRequest(servletRequest, isChunkedTransferDecodingEnabled);
    TusServletResponse response = new TusServletResponse(servletResponse);

    UploadInfo processedUploadInfo = null;
    boolean wasInProgress = true;

    try (UploadLock lock = acquireUploadLock(method, request.getRequestURI(), ownerKey)) {
      // Evaluate initial progress state safely under the acquired upload lock
      // to avoid uncoordinated disk I/O or race conditions with concurrent requests.
      wasInProgress = checkWasInProgress(request, ownerKey);
      processedUploadInfo = processLockedRequest(method, request, response, ownerKey);

    } catch (TusException e) {
      log.error("Unable to lock upload for request URI " + request.getRequestURI(), e);
      response.setHeader(HttpHeader.CONTENT_LENGTH, null);
      response.sendError(e.getStatus(), e.getMessage());
    }

    // Only notify completion listeners for standalone/final uploads, not concatenated PARTIAL
    // segments whose data will still be merged into a separate final resource.
    if (wasInProgress
        && processedUploadInfo != null
        && !processedUploadInfo.isUploadInProgress()
        && !UploadType.PARTIAL.equals(processedUploadInfo.getUploadType())) {
      notifyUploadCompletionListeners(processedUploadInfo);
    }

    return processedUploadInfo;
  }

  /**
   * Acquires an upload lock for the given request URI, retrying contended HEAD/DELETE requests.
   * Delegates to {@link #acquireUploadLock(HttpMethod, String, String)} with a {@code null} owner.
   */
  protected UploadLock acquireUploadLock(HttpMethod method, String requestUri)
      throws TusException, IOException {
    return acquireUploadLock(method, requestUri, null);
  }

  /**
   * Acquires an upload lock for {@code requestUri}, verifying {@code ownerKey} ownership on initial
   * contention before emitting lock release signals or exposing lock status.
   */
  protected UploadLock acquireUploadLock(HttpMethod method, String requestUri, String ownerKey)
      throws TusException, IOException {
    UploadLock lock = null;
    int retries = 0;
    // Lock wait loop: retries every LOCK_RETRY_INTERVAL_MS ms up to the configured lockWaitTimeout
    // budget (default 60s / 300 retries). When an in-flight upload is active, requestLockRelease
    // signals it to interrupt and cleanly drain in-flight chunks before releasing the lock.
    while (retries < maxLockRetries) {
      try {
        lock = uploadLockingService.lockUploadByUri(requestUri);
        break;
      } catch (TusException e) {
        // Security (CWE-284/CWE-639): Verify upload ownership on initial contention before
        // triggering requestLockRelease() or returning 423 Locked. Without this check, another
        // tenant sending HEAD or DELETE could forcibly interrupt the owner's active upload stream
        // and emit cross-node .stop signals, or probe active uploads via a 423/404 status oracle.
        if (retries == 0 && isOwnedByDifferentOwner(requestUri, ownerKey)) {
          throw new UploadNotFoundException("The requested upload could not be found.");
        }
        if (HttpMethod.HEAD.equals(method) || HttpMethod.DELETE.equals(method)) {
          // Throttled contention signal: write stop signal on initial contention (retries == 0)
          // and every 12th iteration (~2400ms) rather than every 200ms to avoid write storms on
          // S3/Azure.
          if (retries == 0 || retries % 12 == 0) {
            uploadLockingService.requestLockRelease(requestUri);
          }
          retries++;
          try {
            Thread.sleep(LOCK_RETRY_INTERVAL_MS);
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Lock acquisition retry interrupted", ie);
          }
        } else {
          // Concurrent PATCH requests must fail fast (423/409) rather than waiting in a
          // contention loop, because a resumed PATCH cannot know the actual committed offset
          // without first issuing a HEAD request.
          throw e;
        }
      }
    }
    if (lock == null) {
      lock = uploadLockingService.lockUploadByUri(requestUri);
    }
    return lock;
  }

  /**
   * Checks whether an upload at {@code requestUri} exists and belongs to a different owner than
   * {@code ownerKey}. Reads directly from the unwrapped storage service so rejecting lock
   * acquisition never populates the servlet thread's ThreadLocal cache with another tenant's
   * metadata.
   */
  private boolean isOwnedByDifferentOwner(String requestUri, String ownerKey) throws IOException {
    UploadId id = idFactory.readUploadId(requestUri);
    if (id == null) {
      return false;
    }
    UploadStorageService rawStorage = unwrapStorageService(this.uploadStorageService);
    UploadInfo existing = rawStorage.getUploadInfo(id);
    return existing != null && !Objects.equals(existing.getOwnerKey(), ownerKey);
  }

  /**
   * Method to retrieve the bytes that were uploaded to a specific upload represented by {@link
   * UploadInfo}. Validates the owner key under an exclusive upload lock.
   *
   * @param uploadInfo The upload info representing the upload
   * @return An {@link InputStream} that will stream the uploaded bytes, or null if uploadInfo is
   *     null, not found, or the owner key does not match
   * @throws IOException When retrieving the uploaded bytes fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public InputStream getUploadedBytes(UploadInfo uploadInfo) throws IOException, TusException {
    if (uploadInfo == null || uploadInfo.getId() == null) {
      return null;
    }
    return getUploadedBytes(uploadInfo.getId(), uploadInfo.getOwnerKey());
  }

  /**
   * Method to retrieve the bytes that were uploaded to a specific upload represented by {@link
   * UploadInfo} and matching the given owner key.
   *
   * @param uploadInfo The upload info representing the upload
   * @param ownerKey The expected owner key of the upload
   * @return An {@link InputStream} that will stream the uploaded bytes, or null if uploadInfo is
   *     null, not found, or the owner key does not match
   * @throws IOException When retrieving the uploaded bytes fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public InputStream getUploadedBytes(UploadInfo uploadInfo, String ownerKey)
      throws IOException, TusException {
    if (uploadInfo == null || uploadInfo.getId() == null) {
      return null;
    }
    return getUploadedBytes(uploadInfo.getId(), ownerKey);
  }

  /**
   * Method to retrieve the bytes that were uploaded to a specific upload represented by {@link
   * UploadId}.
   *
   * @param uploadId The ID of the upload
   * @return An {@link InputStream} that will stream the uploaded bytes, or null if uploadId is null
   *     or not found
   * @throws IOException When retrieving the uploaded bytes fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public InputStream getUploadedBytes(UploadId uploadId) throws IOException, TusException {
    return getUploadedBytes(uploadId, null);
  }

  /**
   * Method to retrieve the bytes that were uploaded to a specific upload represented by {@link
   * UploadId} and matching the given owner key.
   *
   * @param uploadId The ID of the upload
   * @param ownerKey The expected owner key of the upload
   * @return An {@link InputStream} that will stream the uploaded bytes, or null if uploadId is
   *     null, not found, or the owner key does not match
   * @throws IOException When retrieving the uploaded bytes fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public InputStream getUploadedBytes(UploadId uploadId, String ownerKey)
      throws IOException, TusException {
    if (uploadId == null) {
      return null;
    }
    UploadLock lock = lockUploadByUri(uploadId.toString());
    boolean streamCreated = false;
    try {
      UploadInfo storedInfo = uploadStorageService.getUploadInfo(uploadId);
      if (storedInfo == null || !Objects.equals(storedInfo.getOwnerKey(), ownerKey)) {
        return null;
      }
      InputStream bytesStream = uploadStorageService.getUploadedBytes(uploadId);
      InputStream wrapped = wrapStreamWithLock(lock, bytesStream);
      streamCreated = wrapped != null;
      return wrapped;
    } finally {
      if (!streamCreated && lock != null) {
        closeLockQuietly(lock, uploadId);
      }
    }
  }

  /**
   * Method to retrieve the bytes that were uploaded to a specific upload URI.
   *
   * @param uploadUri The URI of the upload
   * @return An {@link InputStream} that will stream the uploaded bytes
   * @throws IOException When the retreiving the uploaded bytes fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public InputStream getUploadedBytes(String uploadUri) throws IOException, TusException {
    return getUploadedBytes(uploadUri, null);
  }

  /**
   * Method to retrieve the bytes that were uploaded to a specific upload URI.
   *
   * @param uploadUri The URI of the upload
   * @param ownerKey The key of the owner of this upload
   * @return An {@link InputStream} that will stream the uploaded bytes
   * @throws IOException When the retreiving the uploaded bytes fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public InputStream getUploadedBytes(String uploadUri, String ownerKey)
      throws IOException, TusException {
    if (uploadUri == null) {
      return null;
    }
    UploadLock lock = lockUploadByUri(uploadUri);
    boolean streamCreated = false;
    try {
      InputStream bytesStream = uploadStorageService.getUploadedBytes(uploadUri, ownerKey);
      InputStream wrapped = wrapStreamWithLock(lock, bytesStream);
      streamCreated = wrapped != null;
      return wrapped;
    } finally {
      if (!streamCreated && lock != null) {
        closeLockQuietly(lock, uploadUri);
      }
    }
  }

  private InputStream wrapStreamWithLock(UploadLock lock, InputStream bytesStream) {
    if (bytesStream == null) {
      return null;
    }
    if (lock != null) {
      return new LockHoldingInputStream(bytesStream, lock);
    }
    return bytesStream;
  }

  private void closeLockQuietly(UploadLock lock, Object resourceId) {
    try {
      lock.close();
    } catch (Exception closeEx) {
      log.warn(
          "Failed to close upload lock after failure retrieving bytes for {}", resourceId, closeEx);
    }
  }

  /**
   * Get the information on the upload corresponding to the given upload ID.
   *
   * @param uploadId The ID of the upload
   * @return Information on the upload, or null if not found
   * @throws IOException When retrieving the upload information fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public UploadInfo getUploadInfo(UploadId uploadId) throws IOException, TusException {
    return getUploadInfo(uploadId, null);
  }

  /**
   * Get the information on the upload corresponding to the given upload ID and matching the given
   * owner key.
   *
   * @param uploadId The ID of the upload
   * @param ownerKey The expected owner key of the upload
   * @return Information on the upload, or null if not found or the owner key does not match
   * @throws IOException When retrieving the upload information fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public UploadInfo getUploadInfo(UploadId uploadId, String ownerKey)
      throws IOException, TusException {
    if (uploadId == null) {
      return null;
    }
    try (UploadLock lock = lockUploadByUri(uploadId.toString())) {
      UploadInfo storedInfo = uploadStorageService.getUploadInfo(uploadId);
      if (storedInfo == null || !Objects.equals(storedInfo.getOwnerKey(), ownerKey)) {
        return null;
      }
      return storedInfo;
    }
  }

  /**
   * Get the information on the upload corresponding to the given upload URI.
   *
   * @param uploadUri The URI of the upload
   * @return Information on the upload
   * @throws IOException When retrieving the upload information fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public UploadInfo getUploadInfo(String uploadUri) throws IOException, TusException {
    return getUploadInfo(uploadUri, null);
  }

  /**
   * Get the information on the upload corresponding to the given upload URI.
   *
   * @param uploadUri The URI of the upload
   * @param ownerKey The key of the owner of this upload
   * @return Information on the upload
   * @throws IOException When retrieving the upload information fails
   * @throws TusException When the upload is still in progress or cannot be found
   */
  public UploadInfo getUploadInfo(String uploadUri, String ownerKey)
      throws IOException, TusException {
    try (UploadLock lock = lockUploadByUri(uploadUri)) {

      return uploadStorageService.getUploadInfo(uploadUri, ownerKey);
    }
  }

  /**
   * Method to delete an upload associated with the given {@link UploadInfo}. Invoke this method if
   * you no longer need the upload. Validates the owner key under an exclusive upload lock.
   *
   * @param uploadInfo The upload info representing the upload to delete
   * @throws IOException When deleting the upload fails
   * @throws TusException When the upload cannot be found or deleted
   */
  public void deleteUpload(UploadInfo uploadInfo) throws IOException, TusException {
    if (uploadInfo != null && uploadInfo.getId() != null) {
      deleteUpload(uploadInfo.getId(), uploadInfo.getOwnerKey());
    }
  }

  /**
   * Method to delete an upload associated with the given {@link UploadInfo} and matching the given
   * owner key. Invoke this method if you no longer need the upload.
   *
   * @param uploadInfo The upload info representing the upload to delete
   * @param ownerKey The expected owner key of the upload
   * @throws IOException When deleting the upload fails
   * @throws TusException When the upload cannot be found or deleted
   */
  public void deleteUpload(UploadInfo uploadInfo, String ownerKey)
      throws IOException, TusException {
    if (uploadInfo != null && uploadInfo.getId() != null) {
      deleteUpload(uploadInfo.getId(), ownerKey);
    }
  }

  /**
   * Method to delete an upload associated with the given {@link UploadId}. Invoke this method if
   * you no longer need the upload.
   *
   * @param uploadId The ID of the upload to delete
   * @throws IOException When deleting the upload fails
   * @throws TusException When the upload cannot be locked
   */
  public void deleteUpload(UploadId uploadId) throws IOException, TusException {
    deleteUpload(uploadId, null);
  }

  /**
   * Method to delete an upload associated with the given {@link UploadId} and matching the given
   * owner key. Invoke this method if you no longer need the upload.
   *
   * @param uploadId The ID of the upload to delete
   * @param ownerKey The expected owner key of the upload
   * @throws IOException When deleting the upload fails
   * @throws TusException When the upload cannot be locked
   */
  public void deleteUpload(UploadId uploadId, String ownerKey) throws IOException, TusException {
    if (uploadId == null) {
      return;
    }
    try (UploadLock lock = lockUploadByUri(uploadId.toString())) {
      UploadInfo storedInfo = uploadStorageService.getUploadInfo(uploadId);
      if (storedInfo != null && Objects.equals(storedInfo.getOwnerKey(), ownerKey)) {
        uploadStorageService.terminateUpload(storedInfo);
      }
    }
  }

  /**
   * Method to delete an upload associated with the given upload URL. Invoke this method if you no
   * longer need the upload.
   *
   * @param uploadUri The upload URI
   */
  public void deleteUpload(String uploadUri) throws IOException, TusException {
    deleteUpload(uploadUri, null);
  }

  /**
   * Method to delete an upload associated with the given upload URL. Invoke this method if you no
   * longer need the upload.
   *
   * @param uploadUri The upload URI
   * @param ownerKey The key of the owner of this upload
   */
  public void deleteUpload(String uploadUri, String ownerKey) throws IOException, TusException {
    try (UploadLock lock = lockUploadByUri(uploadUri)) {
      UploadInfo uploadInfo = uploadStorageService.getUploadInfo(uploadUri, ownerKey);
      if (uploadInfo != null) {
        uploadStorageService.terminateUpload(uploadInfo);
      }
    }
  }

  private UploadLock lockUploadByUri(String uploadUri) throws IOException, TusException {
    return uploadLockingService.lockUploadByUri(uploadUri);
  }

  /**
   * This method should be invoked periodically. It will cleanup any expired uploads and stale locks
   *
   * @throws IOException When cleaning fails
   */
  public void cleanup() throws IOException {
    uploadLockingService.cleanupStaleLocks();
    uploadStorageService.cleanupExpiredUploads();
  }

  protected UploadInfo processLockedRequest(
      HttpMethod method, TusServletRequest request, TusServletResponse response, String ownerKey)
      throws IOException {
    ProtocolVersion detectedVersion = detectProtocolVersion(request);

    // Record initial upload offset before request processing starts.
    // If an error occurs (e.g. MaxAppendSizeExceededException), processTusException must only
    // rollback bytes that were actually committed during this request, and never truncate bytes
    // committed by earlier successful requests.
    long initialOffset = 0L;
    try {
      UploadInfo preInfo = resolveUploadInfo(request, null, ownerKey);
      if (preInfo != null) {
        initialOffset = preInfo.getOffset();
      }
    } catch (Exception e) {
      log.debug("Could not resolve initial upload offset: {}", e.getMessage());
    }

    try {
      validateRequest(method, request, ownerKey, detectedVersion);

      executeProcessingByFeatures(method, request, response, ownerKey, detectedVersion);

      return resolveUploadInfo(request, response, ownerKey);

    } catch (TusException e) {
      processTusException(method, request, response, ownerKey, e, detectedVersion, initialOffset);
      return null;
    } catch (RuntimeException e) {
      // Catch unexpected RuntimeException (e.g. NPE in custom extension) and convert it to an
      // internal server error TusException so that it routes through standard error handling
      // (RFC 7807 problem details in RUFH mode, or plain error in Tus mode) rather than an
      // unhandled container 500.
      log.error("Unexpected runtime exception processing request " + request.getRequestURI(), e);
      TusException wrapped =
          new TusException(
              HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
              "Internal server error: " + e.getMessage());
      processTusException(
          method, request, response, ownerKey, wrapped, detectedVersion, initialOffset);
      return null;
    }
  }

  private UploadInfo resolveUploadInfo(
      TusServletRequest request, TusServletResponse response, String ownerKey) throws IOException {
    String uploadUri = response != null ? response.getHeader(HttpHeader.LOCATION) : null;
    if (StringUtils.isBlank(uploadUri) && request != null) {
      if (Utils.isCreationEndpoint(request, uploadStorageService)) {
        return null;
      }
      uploadUri = request.getRequestURI();
    }
    if (StringUtils.isNotBlank(uploadUri) && uploadStorageService != null) {
      return uploadStorageService.getUploadInfo(uploadUri, ownerKey);
    }
    return null;
  }

  private boolean checkWasInProgress(TusServletRequest request, String ownerKey) {
    if (request == null || uploadStorageService == null) {
      return true;
    }
    try {
      UploadInfo uploadInfo = resolveUploadInfo(request, null, ownerKey);
      if (uploadInfo != null) {
        return uploadInfo.isUploadInProgress();
      }
    } catch (Exception e) {
      log.debug("Error checking initial upload progress state: {}", e.getMessage());
    }
    return true;
  }

  protected void notifyUploadCompletionListeners(UploadInfo uploadInfo) {
    if (uploadInfo == null || uploadCompletionListeners.isEmpty()) {
      return;
    }
    for (UploadCompletionListener listener : uploadCompletionListeners) {
      try {
        listener.onUploadComplete(uploadInfo, this);
      } catch (Throwable t) {
        log.error(
            "Error executing upload completion listener for upload ID {}: {}",
            uploadInfo.getId(),
            t.getMessage(),
            t);
      }
    }
  }

  public ProtocolVersion detectProtocolVersion(HttpServletRequest request) {
    return Utils.detectProtocolVersion(request, supportedProtocolVersion);
  }

  protected void executeProcessingByFeatures(
      HttpMethod method,
      TusServletRequest servletRequest,
      TusServletResponse servletResponse,
      String ownerKey,
      ProtocolVersion version)
      throws IOException, TusException {

    for (TusExtension feature : enabledFeatures.values()) {
      if (!servletRequest.isProcessedBy(feature)) {
        servletRequest.addProcessor(feature);
        feature.process(
            method,
            servletRequest,
            servletResponse,
            uploadStorageService,
            uploadLockingService,
            ownerKey,
            version);
      }
    }

    // Run postProcess only after all extensions have processed the request without error so
    // default response headers (such as Content-Length: 0) are never applied to error responses.
    for (TusExtension feature : enabledFeatures.values()) {
      feature.postProcess(
          method,
          servletRequest,
          servletResponse,
          uploadStorageService,
          uploadLockingService,
          ownerKey,
          version);
    }
  }

  protected void validateRequest(
      HttpMethod method,
      HttpServletRequest servletRequest,
      String ownerKey,
      ProtocolVersion version)
      throws TusException, IOException {

    for (TusExtension feature : enabledFeatures.values()) {
      feature.validate(
          method, servletRequest, uploadStorageService, uploadLockingService, ownerKey, version);
    }
  }

  protected void processTusException(
      HttpMethod method,
      TusServletRequest request,
      TusServletResponse response,
      String ownerKey,
      TusException exception,
      ProtocolVersion version)
      throws IOException {
    processTusException(method, request, response, ownerKey, exception, version, 0L);
  }

  protected void processTusException(
      HttpMethod method,
      TusServletRequest request,
      TusServletResponse response,
      String ownerKey,
      TusException exception,
      ProtocolVersion version,
      long initialOffset)
      throws IOException {

    int status = exception.getStatus();
    String message = exception.getMessage();

    log.warn(
        "Unable to process request {} {}. Sent response status {} with message \"{}\"",
        method,
        request.getRequestURL(),
        status,
        message);

    response.setStatus(status);

    HttpProblemDetails problemDetails = null;
    try {
      for (TusExtension feature : enabledFeatures.values()) {
        if (!request.isProcessedBy(feature) || feature.mustReprocessOnError(method, version)) {
          request.addProcessor(feature);
          HttpProblemDetails pd =
              feature.handleError(
                  method,
                  request,
                  response,
                  uploadStorageService,
                  uploadLockingService,
                  ownerKey,
                  version,
                  exception);
          if (pd != null) {
            problemDetails = pd;
          }
        }
      }

      // Since an error occurred, only rollback bytes that were actually committed during this
      // request. Capping rollback to (uploadInfo.getOffset() - initialOffset) guarantees that if an
      // uncommitted chunk failed (e.g. MaxAppendSizeExceededException where bytes were read into
      // temp storage but never committed to offset), we do not truncate earlier valid data!
      String uploadUri = Utils.getUploadUri(request, response);
      UploadInfo uploadInfo = uploadStorageService.getUploadInfo(uploadUri, ownerKey);
      if (uploadInfo != null) {
        long committedThisRequest = Math.max(0L, uploadInfo.getOffset() - initialOffset);
        long bytesToRollback = Math.min(request.getBytesRead(), committedThisRequest);
        if (bytesToRollback > 0) {
          uploadStorageService.removeLastNumberOfBytes(uploadInfo, bytesToRollback);
        }
      }

    } catch (TusException ex) {
      log.warn("An exception occurred while handling another exception", ex);
    }

    // If one of the features has already committed a response, we don't need to send an error
    // response. Otherwise, we send the error response with the status and message from the
    // exception.
    if (!response.isCommitted()) {
      response.setStatus(status);
      if (problemDetails != null) {
        problemDetails.writeTo(response);
      } else if (status == 460) {
        // Non-standard HTTP status 460 (Checksum Mismatch) is not recognized by standard
        // servlet container error controllers (such as Spring Boot's BasicErrorController),
        // which would cause sendError() to fail with an unhandled IllegalArgumentException
        // and degrade to HTTP 500. We explicitly set the status and omit sendError().
        response.setHeader(HttpHeader.CONTENT_LENGTH, null);
        response.setStatus(status);
      } else {
        response.setHeader(HttpHeader.CONTENT_LENGTH, null);
        response.sendError(status, message);
      }
    }
  }

  private void updateSupportedHttpMethods() {
    supportedHttpMethods.clear();
    for (TusExtension tusFeature : enabledFeatures.values()) {
      supportedHttpMethods.addAll(tusFeature.getMinimalSupportedHttpMethods());
    }
  }

  private void prepareCacheIfEnabled() {
    UploadStorageService rawStorage = unwrapStorageService(this.uploadStorageService);
    UploadLockingService rawLocking = unwrapLockingService(this.uploadLockingService);

    if (isThreadLocalCacheEnabled && rawStorage != null) {
      ThreadLocalCachedStorageAndLockingService service =
          new ThreadLocalCachedStorageAndLockingService(rawStorage, rawLocking);
      service.setIdFactory(this.idFactory);
      this.uploadStorageService = service;
      this.uploadLockingService = service;
    } else {
      this.uploadStorageService = rawStorage;
      this.uploadLockingService = rawLocking;
    }
  }

  private UploadStorageService unwrapStorageService(UploadStorageService service) {
    if (service instanceof ThreadLocalCachedStorageAndLockingService cached) {
      return cached.getStorageServiceDelegate();
    }
    return service;
  }

  private UploadLockingService unwrapLockingService(UploadLockingService service) {
    if (service instanceof ThreadLocalCachedStorageAndLockingService cached) {
      return cached.getLockingServiceDelegate();
    }
    return service;
  }

  private void closeQuietly(Closeable service) {
    if (service != null) {
      try {
        service.close();
      } catch (Exception e) {
        log.warn("Error closing replaced service instance: {}", e.getMessage());
      }
    }
  }

  /**
   * Closes underlying storage and locking services, releasing background threads and resources.
   *
   * @throws IOException If closing fails
   */
  @Override
  public void close() throws IOException {
    if (uploadStorageService instanceof ThreadLocalCachedStorageAndLockingService) {
      // Cache wrapper owns and closes both the locking and storage delegates once.
      uploadStorageService.close();
      return;
    }
    try {
      if (uploadLockingService != null) {
        uploadLockingService.close();
      }
    } finally {
      if (uploadStorageService != null) {
        uploadStorageService.close();
      }
    }
  }

  /**
   * FilterInputStream wrapper that retains an active {@link UploadLock} until the consumer closes
   * the stream.
   *
   * <p>This prevents concurrent DELETE or PATCH requests from corrupting, modifying, or truncating
   * upload data while a caller is actively reading the stream.
   */
  private static class LockHoldingInputStream extends FilterInputStream {

    private final UploadLock lock;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    protected LockHoldingInputStream(InputStream in, UploadLock lock) {
      super(Objects.requireNonNull(in, "InputStream must not be null"));
      this.lock = Objects.requireNonNull(lock, "UploadLock must not be null");
    }

    @Override
    public void close() throws IOException {
      if (closed.compareAndSet(false, true)) {
        try {
          super.close();
        } finally {
          lock.close();
        }
      }
    }
  }
}
