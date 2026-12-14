package edu.harvard.mcz.imagecapture.tests;

import static org.junit.Assert.*;

import edu.harvard.mcz.imagecapture.data.HibernateUtil;
import edu.harvard.mcz.imagecapture.data.NahimaManager;
import edu.harvard.mcz.imagecapture.entity.Specimen;
import edu.harvard.mcz.imagecapture.entity.fixed.WorkFlowStatus;
import edu.harvard.mcz.imagecapture.exceptions.SaveFailedException;
import edu.harvard.mcz.imagecapture.jobs.NahimaExportJob;
import edu.harvard.mcz.imagecapture.lifecycle.SpecimenLifeCycle;
import edu.harvard.mcz.imagecapture.serializer.nahima.Specimen2JSONSerializer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONObject;
import org.junit.Test;

/** Guards against duplicated, lost or wrongly marked records in the export. */
public class TestNahimaExportSafety {

	/** Never talks to a server: searches find nothing, creations succeed. */
	private static class OfflineNahimaManager extends NahimaManager {
		int creations = 0;

		OfflineNahimaManager() throws IOException, InterruptedException {
			super("https://nahima.invalid", "user", "pass", false, false);
		}

		@Override
		protected void startSessionAndRetrieveToken() {
		}

		@Override
		protected void login() {
		}

		@Override
		protected String postRequest(String url, String data, Map<String, String> headers) {
			if (url.contains("/search")) {
				return "{\"objects\":[]}";
			}
			creations++;
			return "[{\"_uuid\":\"u\",\"_objecttype\":\"genus\",\"genus\":{\"_id\":1}}]";
		}

		@Override
		public JSONObject findObjectByUuid(String uuid) {
			return new JSONObject("{\"_objecttype\":\"genus\",\"genus\":{\"_id\":1}}");
		}

		static String redacted(String text) {
			return redact(text);
		}
	}

	private static class ExposedExportJob extends NahimaExportJob {
		void mark(SpecimenLifeCycle sls, Specimen exported, Date loadedAt) throws SaveFailedException {
			markAsExported(sls, exported, "7@test", loadedAt);
		}
	}

	@Test
	public void missingObjectIsCreatedOnlyOnce() throws Exception {
		Map<String, Map<String, JSONObject>> shared = new ConcurrentHashMap<>();
		OfflineNahimaManager first = new OfflineNahimaManager();
		OfflineNahimaManager second = new OfflineNahimaManager();
		first.shareCreatedObjects(shared);
		second.shareCreatedObjects(shared);

		first.resolveGenus("Papilio");
		first.resolveGenus("Papilio");
		second.resolveGenus("Papilio");
		assertEquals(1, first.creations + second.creations);

		first.resolveSex("female");
		second.resolveSex("female");
		assertEquals(2, first.creations + second.creations);
	}

	@Test
	public void sameNameWithOtherContentIsAnotherObject() throws Exception {
		OfflineNahimaManager manager = new OfflineNahimaManager();
		manager.askToCreate(new JSONObject().put("vorname", "H."), "Meier", "person", "mask", null);
		manager.askToCreate(new JSONObject().put("vorname", "H."), "Meier", "person", "mask", null);
		assertEquals(1, manager.creations);

		manager.askToCreate(new JSONObject().put("vorname", "K."), "Meier", "person", "mask", null);
		assertEquals(2, manager.creations);
	}

	@Test(expected = UncheckedIOException.class)
	public void unreachableNahimaFailsTheSpecimenInsteadOfDroppingFields() throws Exception {
		NahimaManager offline = new OfflineNahimaManager() {
			@Override
			public JSONObject resolveSpecificEpithet(String epithet) throws IOException {
				throw new IOException("connection reset");
			}
		};
		new Specimen2JSONSerializer(offline).serialize2JSON(new Specimen());
	}

	@Test
	public void blankBarcodeDoesNotExportEverything() throws Exception {
		NahimaExportJob job = new NahimaExportJob();
		job.setOneSpecimenToExportBarcode("   ");
		job.start();

		assertEquals(0, job.getTotalCount());
		assertEquals(NahimaExportJob.STATUS_DATASHOT_FAILED, job.getStatus());
		assertNotNull(job.getLastException());
	}

	@Test
	public void editMadeDuringTheExportIsKept() throws Exception {
		HibernateUtil.getTestSessionFactory();
		SpecimenLifeCycle sls = new SpecimenLifeCycle();
		Specimen specimen = new Specimen();
		specimen.setBarcode("NAHIMA_SAFETY_1");
		specimen.setTypeStatus("Not a Type");
		specimen.setWorkFlowStatus(WorkFlowStatus.STAGE_CLEAN);
		specimen.setDateCreated(new Date());
		sls.persist(specimen);
		try {
			Specimen exported = sls.findById(specimen.getSpecimenId());
			Date loadedAt = new Date();
			Specimen edited = sls.findById(specimen.getSpecimenId());
			edited.setDrawerNumber("12");
			sls.attachDirty(edited);

			new ExposedExportJob().mark(sls, exported, loadedAt);

			Specimen stored = sls.findById(specimen.getSpecimenId());
			assertEquals("7@test", stored.getNahimaId());
			assertEquals("12", stored.getDrawerNumber());
			// edited since it was read, so it must not be closed for editing
			assertEquals(WorkFlowStatus.STAGE_CLEAN, stored.getWorkFlowStatus());
		} finally {
			sls.deleteSpecimenByBarcode("NAHIMA_SAFETY_1");
		}
	}

	@Test
	public void secretsAreNotLogged() {
		String logged = OfflineNahimaManager
				.redacted("https://x/api?access_token=abc123&a=1 password=hunter2&client_secret=s3 {\"token\":\"t9\"}");
		assertFalse(logged, logged.contains("abc123"));
		assertFalse(logged, logged.contains("hunter2"));
		assertFalse(logged, logged.contains("s3"));
		assertFalse(logged, logged.contains("t9"));
		assertTrue(logged.contains("a=1"));
	}
}
