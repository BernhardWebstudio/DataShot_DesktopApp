package edu.harvard.mcz.imagecapture.jobs;

import edu.harvard.mcz.imagecapture.ImageCaptureProperties;
import edu.harvard.mcz.imagecapture.Singleton;
import edu.harvard.mcz.imagecapture.data.RunStatus;
import edu.harvard.mcz.imagecapture.interfaces.RunnableJob;
import edu.harvard.mcz.imagecapture.interfaces.RunnerListener;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class ThumbnailBuilderJob implements Runnable, RunnableJob {

	private static final Logger log = LoggerFactory.getLogger(ThumbnailBuilderJob.class);
	File startPoint;
	AtomicInteger thumbnailCounter;
	String thumbHeight;
	String thumbWidth;
	private Date thumbStartTime = null;
	// set by cancel() from another thread
	private volatile int thumbRunStatus = RunStatus.STATUS_NEW;
	private int thumbPercentComplete = 0;
	private ArrayList<RunnerListener> thumbListeners = null;

	public ThumbnailBuilderJob(File aStartPoint, AtomicInteger counter) {
		thumbnailCounter = counter;
		startPoint = aStartPoint;
		thumbHeight = Singleton.getSingletonInstance().getProperties().getProperties()
				.getProperty(ImageCaptureProperties.KEY_THUMBNAIL_HEIGHT);
		thumbWidth = Singleton.getSingletonInstance().getProperties().getProperties()
				.getProperty(ImageCaptureProperties.KEY_THUMBNAIL_WIDTH);
		thumbInit();
	}

	public ThumbnailBuilderJob(File aStartPoint, int thumbHeightPixels, int thumbWidthPixels, AtomicInteger counter) {
		thumbnailCounter = counter;
		startPoint = aStartPoint;
		thumbHeight = Integer.toString(thumbHeightPixels);
		thumbWidth = Integer.toString(thumbWidthPixels);
		if (thumbHeightPixels < 10) {
			thumbHeight = Singleton.getSingletonInstance().getProperties().getProperties()
					.getProperty(ImageCaptureProperties.KEY_THUMBNAIL_HEIGHT);
		}
		if (thumbWidthPixels < 10) {
			thumbWidth = Singleton.getSingletonInstance().getProperties().getProperties()
					.getProperty(ImageCaptureProperties.KEY_THUMBNAIL_WIDTH);
		}
		thumbInit();
	}

	protected void thumbInit() {
		thumbListeners = new ArrayList<RunnerListener>();
	}

	@Override
	public void run() {
		if (thumbRunStatus == RunStatus.STATUS_CANCEL_REQUESTED) {
			return;
		}
		thumbStartTime = new Date();
		thumbRunStatus = RunStatus.STATUS_RUNNING;
		setThumbPercentComplete(0);
		Singleton.getSingletonInstance().getJobList().addJob(this);
		try {
			if (startPoint.isDirectory() && !startPoint.getName().equals("thumbs")) {
				buildThumbnails();
			}
		} finally {
			Singleton.getSingletonInstance().getMainFrame().setStatusMessage("Thumbnail Generation Complete.");
			Singleton.getSingletonInstance().getJobList().removeJob(this);
		}
	}

	private void buildThumbnails() {
		String imageRegex = Singleton.getSingletonInstance().getProperties().getProperties()
				.getProperty(ImageCaptureProperties.KEY_IMAGEREGEX);
		File[] files = startPoint
				.listFiles(file -> file.isFile() && file.canRead() && file.getName().matches(imageRegex));
		if (files == null || files.length == 0) {
			log.debug("No image files found in {}", startPoint.getPath());
			return;
		}
		File thumbsDir = new File(startPoint, "thumbs");
		if (!thumbsDir.isDirectory() && !thumbsDir.mkdir()) {
			log.error("Unable to create {}", thumbsDir.getPath());
			return;
		}
		int width;
		int height;
		try {
			width = Integer.parseInt(thumbWidth.trim());
			height = Integer.parseInt(thumbHeight.trim());
		} catch (NumberFormatException e) {
			log.error("Invalid thumbnail size {}x{}", thumbWidth, thumbHeight);
			return;
		}
		int done = 0;
		int created = 0;
		for (File file : files) {
			if (thumbRunStatus == RunStatus.STATUS_CANCEL_REQUESTED) {
				break;
			}
			File target = new File(thumbsDir, file.getName());
			if (!target.exists()) {
				// one unreadable image must not stop the remaining thumbnails
				try {
					BufferedImage source = ImageIO.read(file);
					if (source == null) {
						log.error("Not a readable image, no thumbnail for {}", file.getPath());
					} else {
						BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
						Graphics2D g = img.createGraphics();
						try {
							g.drawImage(source.getScaledInstance(width, height, Image.SCALE_SMOOTH), 0, 0, null);
						} finally {
							g.dispose();
						}
						ImageIO.write(img, "jpg", target);
						created++;
					}
				} catch (IOException e) {
					log.error("Thumbnail generation failed for {}: {}", file.getPath(), e.getMessage());
				}
			}
			done++;
			setThumbPercentComplete((int) (100L * done / files.length));
		}
		if (created > 0) {
			thumbnailCounter.incrementAndGet();
			log.debug("Created {} thumbnails in {}", created, startPoint.getPath());
		}
	}

	/**
	 * @see RunnableJob#start()
	 */
	@Override
	public void start() {
		run();
	}

	/**
	 * @see RunnableJob#stop()
	 */
	@Override
	public boolean stop() {
		// TODO Auto-generated method stub
		return false;
	}

	/**
	 * @see RunnableJob#cancel()
	 */
	@Override
	public boolean cancel() {
		thumbRunStatus = RunStatus.STATUS_CANCEL_REQUESTED;
		return false;
	}

	/**
	 * @see RunnableJob#getStatus()
	 */
	@Override
	public int getStatus() {
		return thumbRunStatus;
	}

	/**
	 * @see RunnableJob#percentComplete()
	 */
	@Override
	public int percentComplete() {
		return thumbPercentComplete;
	}

	protected void setThumbPercentComplete(int aPercentage) {
		// set value
		thumbPercentComplete = aPercentage;
		log.debug("Setting thumbnail building percentage completed to {}", thumbPercentComplete);
		// notify listeners
		Iterator<RunnerListener> i = thumbListeners.iterator();
		while (i.hasNext()) {
			i.next().notifyListener(thumbPercentComplete, this);
		}
	}

	/**
	 * @see RunnableJob#registerListener(RunnerListener)
	 */
	@Override
	public boolean registerListener(RunnerListener aJobListener) {
		if (thumbListeners == null) {
			thumbInit();
		}
		return thumbListeners.add(aJobListener);
	}

	/**
	 * @see RunnableJob#getName()
	 */
	@Override
	public String getName() {
		return "Thumbnail Generation in: " + startPoint;
	}

	/**
	 * @see RunnableJob#getStartTime()
	 */
	@Override
	public Date getStartTime() {
		return thumbStartTime;
	}

} // end class ThumbnailBuilder
