package edu.harvard.mcz.imagecapture.tests;

import edu.harvard.mcz.imagecapture.data.HibernateUtil;
import edu.harvard.mcz.imagecapture.entity.Collector;
import edu.harvard.mcz.imagecapture.entity.Number;
import edu.harvard.mcz.imagecapture.entity.Specimen;
import edu.harvard.mcz.imagecapture.lifecycle.SpecimenLifeCycle;
import edu.harvard.mcz.imagecapture.ui.binding.FormBindingContext;
import edu.harvard.mcz.imagecapture.ui.component.AutoCompleteHelper;
import edu.harvard.mcz.imagecapture.ui.component.JTableWithRowBorder;
import edu.harvard.mcz.imagecapture.ui.tablemodel.CollectorTableModel;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.DefaultCellEditor;
import javax.swing.JComboBox;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import javax.swing.table.DefaultTableModel;
import javax.swing.text.JTextComponent;
import junit.framework.TestCase;
import org.hibernate.Session;
import org.hibernate.Transaction;

public class TestSearchAndEditRegressions extends TestCase {

	/** Typing a new name in a table cell must not commit the first suggestion. */
	public void testAutoCompleteInTableCellKeepsTyping() throws Exception {
		JTable table = new JTable(new DefaultTableModel(new Object[][]{{""}}, new Object[]{"Collector"}));
		JComboBox<String> combo = new JComboBox<>(new String[]{"Meier", "Mueller"});
		AutoCompleteHelper.decorate(combo);
		table.getColumnModel().getColumn(0).setCellEditor(new DefaultCellEditor(combo));
		table.editCellAt(0, 0);
		JTextComponent editor = (JTextComponent) combo.getEditor().getEditorComponent();

		// each step runs on the UI thread, so the completion is highlighted before the
		// next keystroke, as with a real user
		SwingUtilities.invokeAndWait(() -> {
			editor.selectAll();
			editor.replaceSelection("M");
		});
		SwingUtilities.invokeAndWait(() -> assertTrue(table.isEditing()));
		SwingUtilities.invokeAndWait(() -> editor.replaceSelection("uster"));
		SwingUtilities.invokeAndWait(() -> assertTrue(table.getCellEditor().stopCellEditing()));

		assertEquals("Muster", table.getValueAt(0, 0));
	}

	/**
	 * A renamed, unsaved collector changes its hash code and must stay deletable.
	 */
	public void testDeleteRenamedCollector() {
		Set<Collector> collectors = new HashSet<>();
		CollectorTableModel model = new CollectorTableModel(collectors);
		model.addCollector(new Collector(new Specimen(), ""));
		model.setValueAt("Smith", 0, 0);

		model.deleteRow(0);

		assertTrue(collectors.isEmpty());
	}

	public void testCommittedCellEditNotifiesListeners() {
		CollectorTableModel model = new CollectorTableModel(new HashSet<>());
		model.addCollector(new Collector(new Specimen(), "Smith"));
		JTableWithRowBorder table = new JTableWithRowBorder(model);
		AtomicInteger changes = new AtomicInteger();
		table.addListener(e -> changes.incrementAndGet());

		table.setValueAt("Smith", 0, 0);
		assertEquals(0, changes.get());

		table.setValueAt("Jones", 0, 0);
		assertEquals(1, changes.get());
	}

	/** A value missing from a fixed pick list must not be replaced on save. */
	public void testNonEditableComboBoxKeepsUnknownValue() {
		FormBindingContext<Specimen> context = new FormBindingContext<>(Specimen.class, true);
		JComboBox<String> box = context.bindComboBox("WorkflowStatus", new String[]{"a", "b"},
				Specimen::getWorkFlowStatus, Specimen::setWorkFlowStatus, cb -> cb.setEditable(false));
		Specimen source = new Specimen();
		source.setWorkFlowStatus("legacy");

		context.readFrom(source);
		Specimen target = new Specimen();
		context.writeTo(target);

		assertEquals("legacy", box.getSelectedItem());
		assertEquals("legacy", target.getWorkFlowStatus());
	}

	/** Number type and value have to match on the same number. */
	public void testCollectionNumberSearchDoesNotMixNumbers() {
		Session session = HibernateUtil.getTestSessionFactory().openSession();
		Transaction tx = session.beginTransaction();
		Specimen specimen = new Specimen();
		specimen.setBarcode("TEST_NUMBER_JOIN");
		specimen.setDateCreated(new Date());
		session.persist(specimen);
		session.persist(new Number(specimen, "111", "Collection Number"));
		session.persist(new Number(specimen, "222", "Other"));
		tx.commit();
		session.close();

		SpecimenLifeCycle lifeCycle = new SpecimenLifeCycle();
		try {
			Map<String, Object> criteria = new HashMap<>();
			criteria.put("numbers.numberType", "Collection Number");
			criteria.put("numbers.number", "222");
			assertEquals(0, lifeCycle.countBy(criteria, true));
			assertTrue(lifeCycle.findSpecimensForTable(criteria, 10, 0, true, "barcode", true).isEmpty());

			criteria.put("numbers.number", "111");
			assertEquals(1, lifeCycle.countBy(criteria, true));
			assertEquals(1, lifeCycle.findSpecimensForTable(criteria, 10, 0, true, "barcode", true).size());
		} finally {
			lifeCycle.delete(lifeCycle.findById(specimen.getSpecimenId()));
		}
	}
}
