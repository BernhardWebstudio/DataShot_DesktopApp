package edu.harvard.mcz.imagecapture.tests;

import edu.harvard.mcz.imagecapture.jobs.Counter;
import edu.harvard.mcz.imagecapture.scanning.BarcodeDetection;
import edu.harvard.mcz.imagecapture.scanning.BarcodeScanner;
import edu.harvard.mcz.imagecapture.scanning.BarcodeScannerChain;
import edu.harvard.mcz.imagecapture.scanning.ScanOptions;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;
import junit.framework.TestCase;

public class TestPreprocessRegressions extends TestCase {

	public void testSequenceAnalysisIgnoresEmptyBarcodes() {
		Counter counter = new Counter();
		counter.logBarcode("");
		counter.logBarcode("ETHZ-ENT0000101");
		counter.logBarcode("ETHZ-ENT0000099");
		counter.logBarcode("ETHZ-ENT0000098");

		assertEquals("Missing barcode numbers: ETHZ-ENT0000100.\n", counter.getBarcodeSequenceDescription());
	}

	public void testRegionScanFallsBackWhenExternalScannerOnlyFindsCodesElsewhere() {
		BarcodeScanner external = scanner("native",
				new BarcodeDetection("elsewhere", new Rectangle(80, 80, 10, 10), "native"));
		BarcodeScanner fallback = scanner("zxing",
				new BarcodeDetection("in-region", new Rectangle(0, 0, 10, 10), "zxing"));
		BarcodeScannerChain chain = new BarcodeScannerChain(List.of(external, fallback));

		List<BarcodeDetection> result = chain.scanRegion(new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB),
				new Rectangle(0, 0, 20, 20), ScanOptions.defaults());

		assertEquals(1, result.size());
		assertEquals("in-region", result.get(0).text());
	}

	private static BarcodeScanner scanner(String id, BarcodeDetection detection) {
		return new BarcodeScanner() {
			@Override
			public String id() {
				return id;
			}

			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public List<BarcodeDetection> detect(BufferedImage image, ScanOptions options) {
				return List.of(detection);
			}
		};
	}
}
