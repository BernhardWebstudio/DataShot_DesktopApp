package edu.harvard.mcz.imagecapture.ui.dialog;

import edu.harvard.mcz.imagecapture.interfaces.GuiProviderForRunnable;
import edu.harvard.mcz.imagecapture.interfaces.ProgressListener;
import edu.harvard.mcz.imagecapture.jobs.NahimaExportJob;
import java.awt.*;
import java.lang.reflect.InvocationTargetException;
import javax.swing.*;
import net.miginfocom.swing.MigLayout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class NahimaExportDialog extends JDialog implements ProgressListener, GuiProviderForRunnable {
	private static final Logger log = LoggerFactory.getLogger(NahimaExportDialog.class);
	private JPanel jContentPanel;
	private JProgressBar progressBar;
	private JTextArea resultsTextField;
	private JButton closeButton;
	private NahimaExportJob job;
	private String staticStatusText;

	public NahimaExportDialog(Frame owner) {
		super(owner);
		initialize();
	}
	public NahimaExportDialog(Frame owner, String oneSpecimenBarcode) {
		super(owner);
		initialize(oneSpecimenBarcode);
	}

	private void initialize() {
		initialize(null);
	}

	private void initialize(String oneSpecimenToExport) {
		this.setPreferredSize(new Dimension(450, 225));
		this.setTitle("Nahima Export");
		this.staticStatusText = "Please do not close this window until the export is done.";
		this.setContentPane(getJContentPane());
		this.setMinimumSize(new Dimension(350, 100));
		this.setSize(new Dimension(550, 225));
		this.pack();
		job = new NahimaExportJob();
		if (oneSpecimenToExport != null) {
			job.setOneSpecimenToExportBarcode(oneSpecimenToExport);
		}
		job.addProgressListener(this);
		Thread runningThread = new Thread(() -> {
			String result;
			try {
				job.run();
				result = job.describeResult();
			} catch (Exception e) {
				log.error("Error when running Nahima export job", e);
				Exception cause = job.getLastException() != null ? job.getLastException() : e;
				result = "Error: " + cause.getMessage();
			}
			showResult(result);
		});
		runningThread.start();
		// TODO: something like
		// https://stackoverflow.com/questions/20269083/make-a-swing-thread-that-show-a-please-wait-jdialog
		// SwingUtilities.invokeLater(job);
	}

	private JPanel getJContentPane() {
		if (jContentPanel == null) {
			jContentPanel = new JPanel(new BorderLayout());
			JPanel jScrollPaneContent = new JPanel();
			jScrollPaneContent.setLayout(new MigLayout("wrap 1, fillx"));
			// add contents
			jScrollPaneContent.add(this.getProgressBar(), "grow");
			jScrollPaneContent.add(this.getResultsTextField(), "grow");
			jScrollPaneContent.add(this.getCloseButton());

			// add the scroll pane content to the panel
			JScrollPane scrollPane = new JScrollPane(jScrollPaneContent);
			scrollPane.setBorder(BorderFactory.createEmptyBorder());
			jContentPanel.add(scrollPane, BorderLayout.CENTER);
		}
		return jContentPanel;
	}

	private JTextArea getResultsTextField() {
		if (resultsTextField == null) {
			resultsTextField = new JTextArea();
			resultsTextField.setEnabled(false);
			resultsTextField.setLineWrap(true);
			resultsTextField.setRows(5);
			resultsTextField.setText(this.staticStatusText);
		}
		return resultsTextField;
	}

	private JProgressBar getProgressBar() {
		if (progressBar == null) {
			progressBar = new JProgressBar(0, 100);
			progressBar.setValue(0);
		}
		return progressBar;
	}

	private void showResult(String result) {
		SwingUtilities.invokeLater(() -> {
			getResultsTextField().setText(result);
			getCloseButton().setEnabled(true);
		});
	}

	@Override
	public void progressChanged(int progress) {
		// called from the export threads
		SwingUtilities.invokeLater(() -> {
			getProgressBar().setValue(progress == 0 ? job.percentComplete() : progress);

			if (job.getStatus() == NahimaExportJob.STATUS_FINISHED) {
				getCloseButton().setEnabled(true);
			}
		});
	}

	@Override
	public void currentWorkStatusChanged(String status) {
		SwingUtilities.invokeLater(() -> getResultsTextField().setText(this.staticStatusText + "\n" + status));
	}

	private JButton getCloseButton() {
		if (closeButton == null) {
			closeButton = new JButton("Close");
			closeButton.setEnabled(false);

			closeButton.addActionListener(actionEvent -> this.setVisible(false));
		}
		return closeButton;
	}

	@Override
	public void invokeOnUIThread(Runnable runnable) throws InterruptedException, InvocationTargetException {
		SwingUtilities.invokeLater(runnable);
	}
}
