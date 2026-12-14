package edu.harvard.mcz.imagecapture.jobs;

import edu.harvard.mcz.imagecapture.ImageCaptureApp;
import edu.harvard.mcz.imagecapture.ImageCaptureProperties;
import edu.harvard.mcz.imagecapture.Singleton;
import edu.harvard.mcz.imagecapture.data.NahimaManager;
import edu.harvard.mcz.imagecapture.entity.ICImage;
import edu.harvard.mcz.imagecapture.entity.Specimen;
import edu.harvard.mcz.imagecapture.entity.fixed.WorkFlowStatus;
import edu.harvard.mcz.imagecapture.exceptions.SaveFailedException;
import edu.harvard.mcz.imagecapture.exceptions.SkipSpecimenException;
import edu.harvard.mcz.imagecapture.interfaces.ProgressListener;
import edu.harvard.mcz.imagecapture.interfaces.RunnableJob;
import edu.harvard.mcz.imagecapture.interfaces.RunnerListener;
import edu.harvard.mcz.imagecapture.lifecycle.SpecimenLifeCycle;
import edu.harvard.mcz.imagecapture.serializer.nahima.Specimen2JSONSerializer;
import edu.harvard.mcz.imagecapture.utility.CastUtility;
import edu.harvard.mcz.imagecapture.utility.FileUtility;
import jakarta.persistence.OptimisticLockException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class NahimaExportJob implements RunnableJob, Runnable {
	private static final Logger log = LoggerFactory.getLogger(NahimaExportJob.class);
	public static int STATUS_NAHIMA_FAILED = 3;
	public static int STATUS_DATASHOT_FAILED = 1;
	public static int STATUS_RUNNING_FINE = 0;
	public static int STATUS_FINISHED = -1;
	public static final String EXPORT_EVENT_TYPE = "DATASHOT_EXPORT";
	private final List<ProgressListener> progressListener = new ArrayList<>();
	private Date start = null;
	private int nrOfSpecimenToProcess = 0;
	private final AtomicInteger currentIndex = new AtomicInteger(0);
	private volatile int status = STATUS_RUNNING_FINE;
	private volatile Exception lastError = null;
	private String oneSpecimenBarcode = null;
	private List<Long> specimenToExport = null;
	private boolean anon = false;
	private ExecutorService executorService;
	private static final int DEFAULT_THREAD_POOL_SIZE = 4;
	private final AtomicInteger processedCount = new AtomicInteger(0);
	private final AtomicInteger newlyExportedCount = new AtomicInteger(0);
	private final AtomicInteger updatedCount = new AtomicInteger(0);
	private final AtomicInteger skippedCount = new AtomicInteger(0);
	private final AtomicInteger failedCount = new AtomicInteger(0);
	private volatile String overallStatus = "Initializing...";

	// specimen which are not in the database, keyed by a negative placeholder id
	private final Map<Long, Specimen> unsavedSpecimen = new ConcurrentHashMap<>();
	// shared by all threads, so that no missing Nahima object is created twice
	private final Map<String, Map<String, JSONObject>> createdNahimaObjects = new ConcurrentHashMap<>();

	// ThreadLocal instances for thread safety
	private ThreadLocal<NahimaManager> threadLocalNahimaManager;
	private ThreadLocal<SpecimenLifeCycle> threadLocalSpecimenLifeCycle;

	public void setOneSpecimenToExportBarcode(String oneSpecimenBarcode) {
		this.oneSpecimenBarcode = oneSpecimenBarcode;
	}

	public void setSpecimenToExport(List<Specimen> specimenToExport) {
		this.specimenToExport = new ArrayList<>();
		long placeholderId = 0;
		for (Specimen specimen : specimenToExport) {
			Long id = specimen.getSpecimenId();
			if (id == null) {
				id = --placeholderId;
				unsavedSpecimen.put(id, specimen);
			}
			this.specimenToExport.add(id);
		}
	}

	public void goAnon() {
		this.anon = true;
	}

	private int getConfiguredThreadPoolSize() {
		Properties properties = Singleton.getSingletonInstance().getProperties().getProperties();
		String threadPoolSizeStr = properties.getProperty(ImageCaptureProperties.KEY_NAHIMA_THREAD_POOL_SIZE,
				String.valueOf(DEFAULT_THREAD_POOL_SIZE));
		try {
			int size = Integer.parseInt(threadPoolSizeStr);
			return Math.max(1, size); // Ensure at least 1 thread
		} catch (NumberFormatException e) {
			log.warn("Invalid thread pool size configuration '{}', using default: {}", threadPoolSizeStr,
					DEFAULT_THREAD_POOL_SIZE);
			return DEFAULT_THREAD_POOL_SIZE;
		}
	}

	@Override
	public void start() throws Exception {
		this.start = new Date();
		// fetch specimen to be exported
		notifyWorkStatusChanged("Loading specimens to export.");
		SpecimenLifeCycle sls = new SpecimenLifeCycle();
		if (this.anon) {
			sls.goAnon();
		}
		if (specimenToExport == null) {
			if (this.oneSpecimenBarcode != null) {
				// a blank barcode must never widen the export to all specimens
				String barcode = this.oneSpecimenBarcode.trim();
				List<Specimen> found = null;
				if (!barcode.isEmpty()) {
					Map<String, Object> queryParams = new HashMap<>();
					queryParams.put("barcode", barcode);
					found = sls.findBy(queryParams);
				}
				if (found == null || found.isEmpty()) {
					finishWithoutExport(STATUS_DATASHOT_FAILED, "No specimen found with barcode '" + barcode + "'.");
					lastError = new IllegalArgumentException(overallStatus);
					return;
				}
				specimenToExport = found.stream().map(Specimen::getSpecimenId).collect(Collectors.toList());
			} else {
				specimenToExport = sls.findIdsToExport();
				if (specimenToExport == null) {
					throw new IllegalStateException("Could not load the specimens to export from the database.");
				}
			}
		}
		if (specimenToExport.isEmpty()) {
			finishWithoutExport(STATUS_FINISHED, "There are no specimens to export.");
			return;
		}
		Collections.shuffle(specimenToExport);
		nrOfSpecimenToProcess = specimenToExport.size();
		notifyProgressChanged();
		notifyWorkStatusChanged(
				"Loaded " + nrOfSpecimenToProcess + " specimen to export to Nahima. This can take a while.");

		// initialize Nahima manager and ThreadLocal instances
		Properties properties = Singleton.getSingletonInstance().getProperties().getProperties();

		// Initialize ThreadLocal instances for thread-safe access
		this.threadLocalNahimaManager = ThreadLocal.withInitial(() -> {
			try {
				NahimaManager manager = new NahimaManager(properties.getProperty(ImageCaptureProperties.KEY_NAHIMA_URL),
						properties.getProperty(ImageCaptureProperties.KEY_NAHIMA_USER),
						properties.getProperty(ImageCaptureProperties.KEY_NAHIMA_PASSWORD),
						properties.getProperty(ImageCaptureProperties.KEY_NAHIMA_CLIENT_ID),
						properties.getProperty(ImageCaptureProperties.KEY_NAHIMA_CLIENT_SECRET),
						CastUtility.castToBoolean(
								properties.getOrDefault(ImageCaptureProperties.KEY_NAHIMA_INTERACTIVE, true)));
				manager.shareCreatedObjects(createdNahimaObjects);
				return manager;
			} catch (IOException | InterruptedException e) {
				log.error("Failed to create thread-local NahimaManager", e);
				throw new RuntimeException("Failed to create thread-local NahimaManager", e);
			}
		});

		this.threadLocalSpecimenLifeCycle = ThreadLocal.withInitial(() -> {
			SpecimenLifeCycle slc = new SpecimenLifeCycle();
			if (this.anon) {
				slc.goAnon();
			}
			return slc;
		});

		// Test the main thread manager creation to ensure configuration is valid
		try {
			NahimaManager testManager = this.threadLocalNahimaManager.get();
			// Validate that the manager was created successfully
			log.debug("Successfully created NahimaManager for thread safety validation");
		} catch (Exception e) {
			lastError = e;
			log.error("Failed to instantiate NahimaManager", e);
			this.status = STATUS_NAHIMA_FAILED;
			throw e;
		}

		// Create thread pool for parallel processing
		int threadPoolSize = getConfiguredThreadPoolSize();
		threadPoolSize = Math.min(threadPoolSize, nrOfSpecimenToProcess);
		executorService = Executors.newFixedThreadPool(threadPoolSize);

		overallStatus = "Starting export with " + threadPoolSize + " threads...";
		notifyWorkStatusChanged(overallStatus);

		try {
			// Submit all specimen processing tasks
			List<Future<Void>> futures = new ArrayList<>();
			for (Long specimenId : specimenToExport) {
				Future<Void> future = executorService.submit(() -> {
					processSpecimen(specimenId);
					return null;
				});
				futures.add(future);
			}

			// Wait for all tasks to complete
			for (Future<Void> future : futures) {
				try {
					future.get();
				} catch (ExecutionException e) {
					Throwable cause = e.getCause();
					if (nrOfSpecimenToProcess == 1) {
						if (cause instanceof RuntimeException) {
							throw (RuntimeException) cause;
						} else if (cause instanceof Exception) {
							throw (Exception) cause;
						} else {
							throw new RuntimeException("Unexpected error during specimen processing (\""
									+ cause.getLocalizedMessage() + "\")", cause);
						}
					} else {
						log.error("Error processing specimen in batch export: {}", cause.getMessage(), cause);
					}
				}
			}

			this.status = (failedCount.get() > 0 && newlyExportedCount.get() == 0 && updatedCount.get() == 0)
					? STATUS_NAHIMA_FAILED
					: STATUS_FINISHED;
			overallStatus = String.format(
					"Export completed! Newly Exported: %d, Updated: %d, Skipped: %d, "
							+ "Failed: %d of %d total specimens",
					newlyExportedCount.get(), updatedCount.get(), skippedCount.get(), failedCount.get(),
					nrOfSpecimenToProcess);
			notifyWorkStatusChanged(overallStatus);
		} finally {
			sendExportEvent();
			// Clean up ThreadLocal instances to prevent memory leaks
			if (threadLocalNahimaManager != null) {
				threadLocalNahimaManager.remove();
			}
			if (threadLocalSpecimenLifeCycle != null) {
				threadLocalSpecimenLifeCycle.remove();
			}

			if (executorService != null) {
				executorService.shutdown();
				try {
					if (!executorService.awaitTermination(60, TimeUnit.SECONDS)) {
						executorService.shutdownNow();
					}
				} catch (InterruptedException e) {
					executorService.shutdownNow();
					Thread.currentThread().interrupt();
				}
			}
		}
	}

	private void finishWithoutExport(int endStatus, String message) {
		this.status = endStatus;
		this.overallStatus = message;
		notifyWorkStatusChanged(message);
		notifyProgressChanged();
	}

	private void processSpecimen(Long specimenId) throws Exception {
		int index = currentIndex.incrementAndGet();
		Specimen specimen = null;

		try {
			// Use thread-local instances for thread safety. Inside the try, so that a
			// failed login or load is counted as a failure.
			NahimaManager threadLocalManager = this.threadLocalNahimaManager.get();
			SpecimenLifeCycle sls = this.threadLocalSpecimenLifeCycle.get();

			// changes saved after this moment still need to be exported
			Date loadedAt = new Date();
			specimen = unsavedSpecimen.containsKey(specimenId)
					? unsavedSpecimen.get(specimenId)
					: sls.findById(specimenId);
			if (specimen == null) {
				throw new IllegalStateException("Specimen with id " + specimenId + " could not be loaded.");
			}
			// check if it hasn't been exported by another instance already
			if (specimen.isExported() && specimen.getDateLastNahimaUpdated() != null
					&& specimen.getDateLastUpdated() != null
					&& specimen.getDateLastNahimaUpdated().after(specimen.getDateLastUpdated())
					&& this.oneSpecimenBarcode == null) {
				log.debug("Skipping export of specimen " + index + "/" + nrOfSpecimenToProcess + " with id "
						+ specimen.getSpecimenId() + ".");
				skippedCount.incrementAndGet();
				updateOverallStatus();
				notifyProgressChanged();
				return;
			}

			log.debug("Exporting specimen " + index + "/" + nrOfSpecimenToProcess + " with id "
					+ specimen.getSpecimenId() + " and barcode " + specimen.getBarcode());
			updateOverallStatus();

			// check if all images are present, otherwise, can skip anyway
			boolean allFound = true;
			for (ICImage image : specimen.getICImages()) {
				String imagePath = FileUtility.findValidFilepath(
						ImageCaptureProperties.assemblePathWithBase(image.getPath(), image.getFilename()),
						image.getPath() + File.separator + image.getFilename(), image.getPath());
				if (!(new File(imagePath)).exists()) {
					log.warn("Image file {} was not found.", imagePath);
					allFound = false;
				}
			}
			if (!allFound) {
				log.debug("Skipping export of specimen " + index + "/" + nrOfSpecimenToProcess + " with id "
						+ specimen.getSpecimenId() + " because not all images were found.");
				skippedCount.incrementAndGet();
				updateOverallStatus();
				notifyProgressChanged();
				return;
			}

			Specimen2JSONSerializer serializer = new Specimen2JSONSerializer(threadLocalManager);

			// map, associate where possible/needed
			JSONObject specimenJson;
			JSONObject existingExport = null;
			boolean isUpdate = false; // Track whether this is an update or new export
			if (specimen.getNahimaId() != null && !specimen.getNahimaId().isEmpty()) {
				try {
					existingExport = threadLocalManager.findObjectByGlobalObjectId(specimen.getNahimaId());
				} catch (IOException | InterruptedException e) {
					log.warn("NoExport: skip specimen exception when searching by global object");
					throw new SkipSpecimenException();
				}
				log.debug("Found specimen to update in Nahima");
				isUpdate = existingExport != null;
				specimenJson = serializer.serialize2JSON(specimen, existingExport);
			} else {
				specimenJson = serializer.serialize2JSON(specimen);
			}

			if (specimenJson == null) {
				log.debug("NoExport: Specimen json null, cannot upload stuff");
				skippedCount.incrementAndGet();
				updateOverallStatus();
				notifyProgressChanged();
				return;
			}

			// upload images
			ArrayList<JSONObject> uploadedImages = new ArrayList<>();
			// somebody is waiting for a single export, a batch can sit out an outage
			boolean single = nrOfSpecimenToProcess == 1;
			int maxAttempts = single ? 3 : 10;
			long retryDelayMs = single ? 5_000L : 5 * 60_000L;
			boolean uploadSucceeded = false;
			int attempts = 0;
			while (!uploadSucceeded) {
				attempts += 1;
				try {
					uploadedImages = threadLocalManager.uploadImagesForSpecimen(specimen, existingExport);
					uploadSucceeded = true;
				} catch (IOException | RuntimeException e) {
					lastError = e;
					log.error("Failed to upload images", e);
					if (attempts >= maxAttempts || !isWorthRetrying(e)) {
						throw new RuntimeException("Failed to upload images: " + e.getMessage(), e);
					}
					// Don't update UI for individual thread retries - too noisy
					try {
						Thread.sleep(attempts * retryDelayMs);
					} catch (InterruptedException e1) {
						log.error("Interrupted while waiting for retry", e1);
						Thread.currentThread().interrupt();
						throw new RuntimeException("Thread interrupted during retry wait", e1);
					}
				}
			}

			log.debug(
					"Uploaded " + uploadedImages.size() + " images for specimen " + index + "/" + nrOfSpecimenToProcess
							+ " with id " + specimen.getSpecimenId() + " and barcode " + specimen.getBarcode());

			// add images
			String barcode = specimen.getBarcode();
			JSONArray mediaAssets = new JSONArray();
			for (JSONObject imageJsonObj : uploadedImages) {
				JSONObject mediaAsset;
				if (imageJsonObj.has("mediaassetpublic")) {
					mediaAsset = imageJsonObj;
				} else {
					Map<String, Object> reducedMediaAssetMap = new HashMap<>() {
						{
							put("_pool", NahimaManager.entomologyPool);
							put("_id", JSONObject.NULL);
							put("_version", 1);
							put("datei", (new JSONArray()).put(new JSONObject(new HashMap<>() {
								{
									put("preferred", true);
									put("_id", imageJsonObj.get("_id"));
								}
							})));
							put("barcode", barcode);
							put("urspruenglicherdateiname", imageJsonObj.get("original_filename"));
							// empty, potentially later relevant stuff
							put("mediaassettyp", JSONObject.NULL);
							put("dateiname", JSONObject.NULL);
							put("dateigroesse", JSONObject.NULL);
							put("titel", JSONObject.NULL);
							put("beschreibung", JSONObject.NULL);
							put("lizenz_dcterms_licence", JSONObject.NULL);
							put("rechteinhaber_person", JSONObject.NULL);
							put("rechteinhaber_koeperschaft", JSONObject.NULL);
							put("aufnahmedatum_dc_date", JSONObject.NULL);
							put("format_dc_format", JSONObject.NULL);
							put("_nested:mediaasset__urheber_dc_creator", new JSONArray());
							put("_nested:mediaasset__schlagworte", new JSONArray());
							put("_reverse_nested:entomologie_mediaassetpublic:mediaassetpublic", new JSONArray());
							put("_reverse_nested:entomologie_mediaassetnonpublic:" + "mediaassetnonpublic",
									new JSONArray());
							put("_reverse_nested:entomologie_mediaassetdeleted:" + "mediaassetdeleted",
									new JSONArray());
							put("_reverse_nested:erdwissenschaften_mediaassetpublic:" + "mediaassetpublic",
									new JSONArray());
							put("_reverse_nested:erdwissenschaften_mediaassetnonpublic:" + "mediaassetnonpublic",
									new JSONArray());
							put("_reverse_nested:erdwissenschaften_mediaassetdeleted:" + "mediaassetdeleted",
									new JSONArray());
							put("_reverse_nested:herbarien_mediaassetpublic:mediaassetpublic", new JSONArray());
							put("_reverse_nested:herbarien_mediaassetnonpublic:" + "mediaassetnonpublic",
									new JSONArray());
							put("_reverse_nested:herbarien_mediaassetdeleted:mediaassetdeleted", new JSONArray());
						}
					};
					JSONObject reducedImageMediaAsset = new JSONObject(reducedMediaAssetMap);
					Map<String, Object> publicMediaAssetMap = new HashMap<>() {
						{
							put("_objecttype", "mediaasset");
							put("_mask", "mediaassetminimal");
							put("_tags", new JSONArray());
							put("mediaasset", reducedImageMediaAsset);
						}
					};
					JSONObject publicMediaAsset = new JSONObject(publicMediaAssetMap);
					// create, reduce
					JSONObject createdMediaAsset = null;
					try {
						createdMediaAsset = threadLocalManager.createObjectInNahima(publicMediaAsset, "mediaasset");
						if (createdMediaAsset.has("code") && createdMediaAsset.getString("code").startsWith("error")) {
							throw new RuntimeException("Failed to save mediaasset in nahima. Error code: "
									+ createdMediaAsset.get("code"));
						}
					} catch (IOException | InterruptedException e) {
						lastError = e;
						log.error("Failed to create new Nahima specimen", e);
						throw new RuntimeException("Failed to create media asset", e);
					}

					Map<String, Object> mediaAssetMap = new HashMap<>() {
						{
							put("_id", JSONObject.NULL);
							put("__idx", 0);
							put("_version", 1);
							put("mediaassetpublic", publicMediaAsset);
						}
					};
					mediaAsset = new JSONObject(mediaAssetMap);

					reducedImageMediaAsset.put("_id", createdMediaAsset.getJSONObject("mediaasset").getInt("_id"));
					publicMediaAsset.put("mediaasset", reducedImageMediaAsset);
					mediaAsset.put("mediaassetpublic", publicMediaAsset);
				}

				mediaAssets.put(mediaAsset);
			}
			// attach media to specimen
			JSONObject imageTarget = (JSONObject) specimenJson.get("entomologie");
			imageTarget.put("_reverse_nested:entomologie_mediaassetpublic:entomologie", mediaAssets);
			specimenJson.put("entomologie", imageTarget); // overwrite loaded value again

			// create in Nahima
			JSONObject result = threadLocalManager.createObjectInNahima(specimenJson, "entomologie");

			// then, finally, mark specimen as exported
			if (specimen.getSpecimenId() != null && specimen.getSpecimenId() > 0) {
				log.debug("Will update the specimen with id " + specimen.getSpecimenId()
						+ " in the database after export.");
				markAsExported(sls, specimen, result.getString("_global_object_id"), loadedAt);
			} else {
				log.debug("No specimen id, will not update the database");
			}
			processedCount.incrementAndGet();
			// Increment the appropriate specific counter based on whether this was an
			// update or new export
			if (isUpdate) {
				updatedCount.incrementAndGet();
			} else {
				newlyExportedCount.incrementAndGet();
			}
			updateOverallStatus();
			notifyProgressChanged();
		} catch (SkipSpecimenException e) {
			log.debug("NoExport: skip specimen exception");
			skippedCount.incrementAndGet();
			updateOverallStatus();
			notifyProgressChanged();
		} catch (Exception e) {
			lastError = e;
			log.error("Failed to export specimen " + index + "/" + nrOfSpecimenToProcess + " with id "
					+ (specimen != null ? specimen.getSpecimenId() : specimenId), e);
			if (nrOfSpecimenToProcess == 1) {
				if (e instanceof SaveFailedException) {
					this.status = STATUS_DATASHOT_FAILED;
				} else {
					this.status = STATUS_NAHIMA_FAILED;
				}
			}
			failedCount.incrementAndGet();
			updateOverallStatus();
			notifyProgressChanged();
			throw e;
		}
	}

	private static boolean isWorthRetrying(Exception e) {
		return !(e instanceof FileNotFoundException || e instanceof IllegalArgumentException
				|| e instanceof JSONException || e instanceof NullPointerException);
	}

	/**
	 * Store the result of the export. Works on a freshly loaded record, as the
	 * specimen may have been edited while it was being uploaded: saving the stale
	 * instance would fail, the Nahima id would be lost and the next export would
	 * create a duplicate.
	 */
	protected void markAsExported(SpecimenLifeCycle sls, Specimen exported, String nahimaId, Date loadedAt)
			throws SaveFailedException {
		String failure = "Specimen " + exported.getBarcode() + " is in Nahima as " + nahimaId
				+ ", but this could not be stored in DataShot";
		for (int attempt = 1;; ++attempt) {
			Specimen current = sls.findById(exported.getSpecimenId());
			if (current == null) {
				throw new SaveFailedException(failure);
			}
			current.setNahimaExported(true);
			current.setNahimaId(nahimaId);
			current.setDateLastNahimaUpdated(loadedAt);
			if (Objects.equals(current.getVersion(), exported.getVersion())
					&& Objects.equals(current.getWorkFlowStatus(), WorkFlowStatus.STAGE_CLEAN)) {
				current.setWorkFlowStatus(WorkFlowStatus.STAGE_DONE);
			}
			try {
				sls.attachDirty(current);
				return;
			} catch (OptimisticLockException e) {
				if (attempt >= 3) {
					throw new SaveFailedException(failure, e);
				}
			}
		}
	}

	@Override
	public boolean stop() {
		// Clean up ThreadLocal instances to prevent memory leaks
		if (threadLocalNahimaManager != null) {
			threadLocalNahimaManager.remove();
		}
		if (threadLocalSpecimenLifeCycle != null) {
			threadLocalSpecimenLifeCycle.remove();
		}

		if (executorService != null && !executorService.isShutdown()) {
			executorService.shutdown();
			try {
				if (!executorService.awaitTermination(30, TimeUnit.SECONDS)) {
					executorService.shutdownNow();
				}
			} catch (InterruptedException e) {
				executorService.shutdownNow();
				Thread.currentThread().interrupt();
			}
		}
		return true;
	}

	@Override
	public boolean cancel() {
		return stop();
	}

	@Override
	public int getStatus() {
		return this.status;
	}

	@Override
	public int percentComplete() {
		if (status == STATUS_FINISHED) {
			return 100;
		}
		// prevent division by 0 or undefined
		if (nrOfSpecimenToProcess < 1) {
			return 0;
		}
		return 100 * (processedCount.get() + skippedCount.get() + failedCount.get()) / nrOfSpecimenToProcess;
	}

	@Override
	public boolean registerListener(RunnerListener aJobListener) {
		return false;
	}

	@Override
	public String getName() {
		return "Export Specimen to Nahima";
	}

	@Override
	public Date getStartTime() {
		return this.start;
	}

	@Override
	public void run() {
		try {
			start();
		} catch (Exception e) {
			if (e instanceof RuntimeException) {
				throw (RuntimeException) e;
			}
			throw new RuntimeException("Runner has been interrupted due to error: " + e.getMessage());
		}
	}

	/**
	 * Register a listener for progress
	 *
	 * @param listener
	 */
	public void addProgressListener(ProgressListener listener) {
		this.progressListener.add(listener);
	}

	/**
	 * Propagate the progress to all the listeners
	 */
	public void notifyProgressChanged() {
		for (ProgressListener listener : progressListener) {
			listener.progressChanged(this.percentComplete());
		}
	}

	/**
	 * Propagate the progress to all the listeners
	 */
	public void notifyWorkStatusChanged(String status) {
		for (ProgressListener listener : progressListener) {
			listener.currentWorkStatusChanged(status);
		}
	}

	/**
	 * Update the overall status message based on current progress
	 */
	private synchronized void updateOverallStatus() {
		int total = processedCount.get() + skippedCount.get() + failedCount.get();
		overallStatus = String.format(
				"Progress: %d/%d specimens | Newly Exported: %d | Updated: %d | " + "Skipped: %d | Failed: %d", total,
				nrOfSpecimenToProcess, newlyExportedCount.get(), updatedCount.get(), skippedCount.get(),
				failedCount.get());
		notifyWorkStatusChanged(overallStatus);
	}

	private void sendExportEvent() {
		if (threadLocalNahimaManager == null) {
			return;
		}
		try {
			NahimaManager manager = threadLocalNahimaManager.get();
			JSONObject info = buildExportEventInfo();
			manager.sendEvent(EXPORT_EVENT_TYPE, info);
			log.debug("Sent export statistics event to Nahima: {}", info);
		} catch (Exception e) {
			log.warn("Failed to send export statistics event to Nahima", e);
		}
	}

	public JSONObject buildExportEventInfo() {
		Date end = new Date();
		long durationMs = this.start != null ? Math.max(0L, end.getTime() - this.start.getTime()) : 0L;
		String statusLabel;
		if (this.status == STATUS_FINISHED) {
			statusLabel = "finished";
		} else if (this.status == STATUS_NAHIMA_FAILED) {
			statusLabel = "nahima_failed";
		} else if (this.status == STATUS_DATASHOT_FAILED) {
			statusLabel = "datashot_failed";
		} else {
			statusLabel = "unknown";
		}

		JSONObject info = new JSONObject();
		info.put("source", "DataShot");
		info.put("version", ImageCaptureApp.getAppVersion());
		info.put("status", statusLabel);
		info.put("total_specimens", nrOfSpecimenToProcess);
		info.put("processed", processedCount.get());
		info.put("newly_exported", newlyExportedCount.get());
		info.put("updated", updatedCount.get());
		info.put("skipped", skippedCount.get());
		info.put("failed", failedCount.get());
		info.put("duration_ms", durationMs);
		if (this.start != null) {
			info.put("started_at", this.start.toInstant().toString());
		}
		info.put("finished_at", end.toInstant().toString());
		if (this.oneSpecimenBarcode != null && !this.oneSpecimenBarcode.isEmpty()) {
			info.put("barcode", this.oneSpecimenBarcode);
		}
		if (this.overallStatus != null && !this.overallStatus.isEmpty()) {
			info.put("summary", this.overallStatus);
		}
		return info;
	}

	/**
	 * @return the last (and probably only) Exception encountered.
	 */
	public Exception getLastException() {
		return lastError;
	}

	/**
	 * @return a user readable description of the outcome
	 */
	public String describeResult() {
		if (failedCount.get() > 0 && lastError != null) {
			return overallStatus + "\nLast error: " + lastError.getMessage();
		}
		return overallStatus;
	}

	/**
	 * @return the total nr. of specimen to process/export
	 */
	public int getTotalCount() {
		return nrOfSpecimenToProcess;
	}

	/**
	 * @return the number of specimen successfully processed
	 */
	public int getProcessedCount() {
		return processedCount.get();
	}

	/**
	 * @return the number of specimen newly exported
	 */
	public int getNewlyExportedCount() {
		return newlyExportedCount.get();
	}

	/**
	 * @return the number of specimen updated
	 */
	public int getUpdatedCount() {
		return updatedCount.get();
	}

	/**
	 * @return the number of specimen skipped
	 */
	public int getSkippedCount() {
		return skippedCount.get();
	}

	/**
	 * @return the number of specimen that failed to process
	 */
	public int getFailedCount() {
		return failedCount.get();
	}
}
