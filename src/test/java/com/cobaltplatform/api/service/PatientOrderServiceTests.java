/*
 * Copyright 2021 The University of Pennsylvania and Penn Medicine
 *
 * Originally created at the University of Pennsylvania and Penn Medicine by:
 * Dr. David Asch; Dr. Lisa Bellini; Dr. Cecilia Livesey; Kelley Kugler; and Dr. Matthew Press.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.cobaltplatform.api.service;

import com.cobaltplatform.api.IntegrationTestExecutor;
import com.cobaltplatform.api.model.api.request.CreateAccountRequest;
import com.cobaltplatform.api.model.api.request.CreatePatientOrderImportRequest;
import com.cobaltplatform.api.model.api.request.CreatePatientOrderNoteRequest;
import com.cobaltplatform.api.model.api.request.DeletePatientOrderNoteRequest;
import com.cobaltplatform.api.model.api.request.FindPatientOrdersRequest;
import com.cobaltplatform.api.model.api.request.FindPatientOrdersRequest.PatientOrderSortColumnId;
import com.cobaltplatform.api.model.api.request.FindPatientOrdersRequest.PatientOrderSortRule;
import com.cobaltplatform.api.model.api.request.FindPatientOrdersRequest.PatientOrdersQueryMode;
import com.cobaltplatform.api.model.api.request.UpdatePatientOrderNoteRequest;
import com.cobaltplatform.api.model.db.Account;
import com.cobaltplatform.api.model.db.AccountSource.AccountSourceId;
import com.cobaltplatform.api.model.db.Institution.InstitutionId;
import com.cobaltplatform.api.model.db.PatientOrder;
import com.cobaltplatform.api.model.db.PatientOrderCareType.PatientOrderCareTypeId;
import com.cobaltplatform.api.model.db.PatientOrderDiagnosis;
import com.cobaltplatform.api.model.db.PatientOrderDisposition.PatientOrderDispositionId;
import com.cobaltplatform.api.model.db.PatientOrderImport;
import com.cobaltplatform.api.model.db.PatientOrderImportType.PatientOrderImportTypeId;
import com.cobaltplatform.api.model.db.PatientOrderNote;
import com.cobaltplatform.api.model.db.Role.RoleId;
import com.cobaltplatform.api.model.service.FindResult;
import com.cobaltplatform.api.model.service.PatientOrderImportResult;
import com.cobaltplatform.api.model.service.PatientOrderOutreachStatusId;
import com.cobaltplatform.api.model.service.SortDirectionId;
import com.cobaltplatform.api.model.service.SortNullsId;
import com.cobaltplatform.api.util.db.DatabaseProvider;
import com.pyranid.Database;
import org.junit.Assert;
import org.junit.Test;

import javax.annotation.concurrent.ThreadSafe;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static java.lang.String.format;

/**
 * @author Transmogrify, LLC.
 */
@ThreadSafe
public class PatientOrderServiceTests {
	@Test
	public void patientOrderImport() {
		IntegrationTestExecutor.runTransactionallyAndForceRollback((app) -> {
			InstitutionId institutionId = InstitutionId.COBALT_IC;
			PatientOrderService patientOrderService = app.getInjector().getInstance(PatientOrderService.class);
			AccountService accountService = app.getInjector().getInstance(AccountService.class);
			Account adminAccount = accountService.findAdminAccountsForInstitution(InstitutionId.COBALT).get(0);

			String csvContent = Files.readString(Path.of("resources/test/ic-order-report.csv"), StandardCharsets.UTF_8);
			String epicPatientJson = Files.readString(Path.of("resources/test/epic-patient.json"), StandardCharsets.UTF_8);

			PatientOrderImportResult patientOrderImportResult = patientOrderService.createPatientOrderImport(new CreatePatientOrderImportRequest() {{
				setCsvContent(csvContent);
				setInstitutionId(institutionId);
				setPatientOrderImportTypeId(PatientOrderImportTypeId.CSV);
				setAccountId(adminAccount.getAccountId());
			}});

			UUID patientOrderImportId = patientOrderImportResult.getPatientOrderImportId();

			PatientOrderImport patientOrderImport = patientOrderService.findPatientOrderImportById(patientOrderImportId).orElse(null);

			Assert.assertNotNull("Unable to read back patient order import after creating it", patientOrderImport);

			List<PatientOrder> patientOrders = patientOrderService.findPatientOrdersByPatientOrderImportId(patientOrderImportId);

			Assert.assertEquals("Unexpected number of patient orders created for import", 8, patientOrders.size());

			for (PatientOrder patientOrder : patientOrders) {
				if (patientOrder.getOrderId().equals("1014")) {
					List<PatientOrderDiagnosis> patientOrderDiagnoses = patientOrderService.findPatientOrderDiagnosesByPatientOrderId(patientOrder.getPatientOrderId());
					Assert.assertEquals("Unexpected number of patient diagnoses for order 1014", 3, patientOrderDiagnoses.size());
				}
			}

			// Simulate MyChart authentication flow -
			// create a patient record, which has patient record SSO attributes that contains an MRN that matches one of the imported orders...
			UUID patientAccountId = accountService.createAccount(new CreateAccountRequest() {{
				setEpicPatientMrn(format("fake-mrn-%s", UUID.randomUUID()));
				setEpicPatientFhirId(format("fake-fhir-id-%s", UUID.randomUUID()));
				setAccountSourceId(AccountSourceId.MYCHART);
				setRoleId(RoleId.PATIENT);
				setInstitutionId(institutionId);
				setSsoAttributesAsJson(epicPatientJson);
			}});

			// ...then confirm the patient was automatically associated with the imported order.
			List<PatientOrder> patientOrdersForTestPatientAccount = patientOrderService.findPatientOrdersByPatientAccountId(patientAccountId);

			Assert.assertEquals("Patient was not automatically associated with imported order", 1, patientOrdersForTestPatientAccount.size());

			// Pull back the orders in the system...
			FindResult<PatientOrder> patientOrderFindResult = patientOrderService.findPatientOrders(new FindPatientOrdersRequest() {{
				setInstitutionId(institutionId);
			}});

			Assert.assertEquals("Patient order find didn't return expected results", 8, patientOrderFindResult.getResults().size());
			Assert.assertEquals("Patient order find didn't return expected results", 8L, (long) patientOrderFindResult.getTotalCount());

			// ...pick the first one, and add a note to it.
			PatientOrder patientOrder = patientOrderFindResult.getResults().get(0);
			UUID patientOrderId = patientOrder.getPatientOrderId();

			UUID patientOrderNoteId = patientOrderService.createPatientOrderNote(new CreatePatientOrderNoteRequest() {{
				setPatientOrderId(patientOrderId);
				setNote("This is a test note");
				setAccountId(adminAccount.getAccountId());
			}});

			PatientOrderNote patientOrderNote = patientOrderService.findPatientOrderNoteById(patientOrderNoteId).get();

			Assert.assertEquals("Patient order note content mismatch after create", "This is a test note", patientOrderNote.getNote());

			patientOrderService.updatePatientOrderNote(new UpdatePatientOrderNoteRequest() {{
				setPatientOrderNoteId(patientOrderNoteId);
				setNote("This is a test note 2");
				setAccountId(adminAccount.getAccountId());
			}});

			patientOrderNote = patientOrderService.findPatientOrderNoteById(patientOrderNoteId).get();

			Assert.assertEquals("Patient order note content mismatch after update", "This is a test note 2", patientOrderNote.getNote());

			// Confirm note exists for the order before deleting, and that it's gone after deleting
			List<PatientOrderNote> patientOrderNotes = patientOrderService.findPatientOrderNotesByPatientOrderId(patientOrder.getPatientOrderId());

			Assert.assertEquals("Patient order note was not associated with patient order", 1, patientOrderNotes.size());

			patientOrderService.deletePatientOrderNote(new DeletePatientOrderNoteRequest() {{
				setPatientOrderNoteId(patientOrderNoteId);
				setAccountId(adminAccount.getAccountId());
			}});

			patientOrderNotes = patientOrderService.findPatientOrderNotesByPatientOrderId(patientOrder.getPatientOrderId());

			Assert.assertEquals("Patient order note was not deleted correctly", 0, patientOrderNotes.size());

			// Assign the patient order to a panel account (normally this is an MHIC)
			List<Account> panelAccounts = patientOrderService.findPanelAccountsByInstitutionId(institutionId);

			Assert.assertEquals("Unexpected number of panel accounts", 4, panelAccounts.size());

			// Confirm the order is not assigned yet
			Assert.assertNull("Patient order was already assigned to a panel account", patientOrder.getPanelAccountId());

			// Pick an arbitrary account to assign to
			Account panelAccount = panelAccounts.get(0);

			patientOrderService.assignPatientOrderToPanelAccount(patientOrder.getPatientOrderId(),
					panelAccount.getAccountId(), adminAccount.getAccountId());

			// Re-read patient order to confirm update worked as expected
			patientOrder = patientOrderService.findPatientOrderById(patientOrder.getPatientOrderId()).get();

			Assert.assertEquals("Patient order panel account assignment failed", panelAccount.getAccountId(), patientOrder.getPanelAccountId());
		});
	}

	@Test
	public void optimizedPatientOrderListPreservesPaginationAndEnrichment() {
		IntegrationTestExecutor.runTransactionallyAndForceRollback(app -> {
			Database database = app.getInjector().getInstance(DatabaseProvider.class).getWritableMasterDatabase();
			PatientOrderService service = app.getInjector().getInstance(PatientOrderService.class);
			PatientOrderListFixture fixture = createPatientOrderListFixture(database);
			UUID archivedOrderId = insertPatientOrder(database, fixture, LocalDate.of(2024, 1, 1), PatientOrderDispositionId.ARCHIVED);
			UUID oldestOpenOrderId = insertPatientOrder(database, fixture, LocalDate.of(2024, 1, 2), PatientOrderDispositionId.OPEN);
			UUID middleOpenOrderId = insertPatientOrder(database, fixture, LocalDate.of(2024, 1, 3), PatientOrderDispositionId.OPEN);
			UUID newestOpenOrderId = insertPatientOrder(database, fixture, LocalDate.of(2024, 1, 4), PatientOrderDispositionId.OPEN);
			insertPatientOrder(database, fixture, LocalDate.of(2024, 1, 5), PatientOrderDispositionId.CLOSED);

			database.execute("""
					UPDATE patient_order SET episode_closed_at=TIMESTAMPTZ '2024-01-01 12:00:00+00'
					WHERE patient_order_id=?
					""", archivedOrderId);
			database.execute("""
					INSERT INTO patient_order_triage_group (
					    patient_order_id, patient_order_care_type_id, patient_order_triage_override_reason_id,
					    patient_order_triage_source_id, account_id
					) VALUES (?, 'SUBCLINICAL', 'NOT_OVERRIDDEN', 'COBALT', ?),
					         (?, 'SPECIALTY', 'NOT_OVERRIDDEN', 'COBALT', ?)
					""", oldestOpenOrderId, fixture.accountId(), oldestOpenOrderId, fixture.accountId());

			FindPatientOrdersRequest request = optimizedPatientOrderListRequest(fixture, 2);
			FindResult<PatientOrder> firstPage = service.findPatientOrders(request);
			Assert.assertEquals(Integer.valueOf(4), firstPage.getTotalCount());
			Assert.assertEquals(List.of(newestOpenOrderId, middleOpenOrderId), patientOrderIds(firstPage));

			request.setPageSize(1);
			Set<PatientOrderCareTypeId> careTypes = new HashSet<>();
			for (int pageNumber : List.of(2, 3)) {
				request.setPageNumber(pageNumber);
				FindResult<PatientOrder> page = service.findPatientOrders(request);
				Assert.assertEquals(Integer.valueOf(4), page.getTotalCount());
				Assert.assertEquals(List.of(oldestOpenOrderId), patientOrderIds(page));
				PatientOrder patientOrder = page.getResults().get(0);
				careTypes.add(patientOrder.getPatientOrderCareTypeId());
				Assert.assertEquals(Instant.parse("2024-01-01T12:00:00Z"), patientOrder.getMostRecentEpisodeClosedAt());
			}
			Assert.assertEquals(Set.of(PatientOrderCareTypeId.SUBCLINICAL, PatientOrderCareTypeId.SPECIALTY), careTypes);

			request.setPageNumber(4);
			FindResult<PatientOrder> emptyPage = service.findPatientOrders(request);
			Assert.assertEquals(Integer.valueOf(0), emptyPage.getTotalCount());
			Assert.assertTrue(emptyPage.getResults().isEmpty());
		});
	}

	@Test
	public void optimizedPatientOrderListAppliesComputedFiltersAndSortsBeforePagination() {
		IntegrationTestExecutor.runTransactionallyAndForceRollback(app -> {
			Database database = app.getInjector().getInstance(DatabaseProvider.class).getWritableMasterDatabase();
			PatientOrderService service = app.getInjector().getInstance(PatientOrderService.class);
			PatientOrderListFixture fixture = createPatientOrderListFixture(database);
			UUID contactedOrderId = insertPatientOrder(database, fixture, LocalDate.of(2024, 1, 1), PatientOrderDispositionId.OPEN);
			// PostgreSQL orders UUIDs by unsigned bytes, which matches the order of their canonical strings.
			Comparator<UUID> uuidOrder = Comparator.comparing(UUID::toString);
			List<UUID> uncontactedOrderIds = Stream.of(
					insertPatientOrder(database, fixture, LocalDate.of(2024, 1, 2), PatientOrderDispositionId.OPEN),
					insertPatientOrder(database, fixture, LocalDate.of(2024, 1, 3), PatientOrderDispositionId.OPEN))
					.sorted(uuidOrder).toList();
			UUID untriagedOrderId = uncontactedOrderIds.get(0);
			UUID triagedOrderId = uncontactedOrderIds.get(1);
			List<UUID> triageGroupIds = Stream.of(UUID.randomUUID(), UUID.randomUUID()).sorted(uuidOrder).toList();
			// Put the first group in the expected sort order last in the insert.
			database.execute("""
					INSERT INTO patient_order_triage_group (
					    patient_order_triage_group_id, patient_order_id, patient_order_care_type_id,
					    patient_order_triage_override_reason_id, patient_order_triage_source_id, account_id
					) VALUES (?, ?, 'SUBCLINICAL', 'NOT_OVERRIDDEN', 'COBALT', ?),
					         (?, ?, 'SPECIALTY', 'NOT_OVERRIDDEN', 'COBALT', ?)
					""", triageGroupIds.get(1), triagedOrderId, fixture.accountId(),
					triageGroupIds.get(0), triagedOrderId, fixture.accountId());
			database.execute("""
					INSERT INTO patient_order_outreach (patient_order_id, account_id, note, outreach_date_time, patient_order_outreach_result_id)
					SELECT ?, ?, 'Test outreach', TIMESTAMP '2024-01-01 12:00:00', patient_order_outreach_result_id
					FROM patient_order_outreach_result
					WHERE patient_order_outreach_type_id='PHONE_CALL' AND patient_order_outreach_result_type_id='NO_ANSWER'
					""", contactedOrderId, fixture.accountId());

			FindPatientOrdersRequest request = optimizedPatientOrderListRequest(fixture, 1);
			request.setPatientOrderOutreachStatusId(PatientOrderOutreachStatusId.HAS_OUTREACH);
			FindResult<PatientOrder> filteredPage = service.findPatientOrders(request);
			Assert.assertEquals(Integer.valueOf(1), filteredPage.getTotalCount());
			Assert.assertEquals(List.of(contactedOrderId), patientOrderIds(filteredPage));

			request.setPatientOrderOutreachStatusId(null);
			PatientOrderSortRule outreachSort = new PatientOrderSortRule();
			outreachSort.setPatientOrderSortColumnId(PatientOrderSortColumnId.OUTREACH_NUMBER);
			outreachSort.setSortDirectionId(SortDirectionId.DESCENDING);
			outreachSort.setSortNullsId(SortNullsId.NULLS_LAST);
			request.setPatientOrderSortRules(List.of(outreachSort));
			List<UUID> expectedOrderIds = List.of(contactedOrderId, untriagedOrderId, triagedOrderId, triagedOrderId);
			List<PatientOrder> sortedRows = new ArrayList<>();
			for (int pageNumber = 0; pageNumber < expectedOrderIds.size(); pageNumber++) {
				request.setPageNumber(pageNumber);
				FindResult<PatientOrder> sortedPage = service.findPatientOrders(request);
				Assert.assertEquals(Integer.valueOf(expectedOrderIds.size()), sortedPage.getTotalCount());
				Assert.assertEquals(List.of(expectedOrderIds.get(pageNumber)), patientOrderIds(sortedPage));
				sortedRows.addAll(sortedPage.getResults());
			}
			Assert.assertEquals(List.of(PatientOrderCareTypeId.SPECIALTY, PatientOrderCareTypeId.SUBCLINICAL), sortedRows.stream()
					.filter(order -> order.getPatientOrderId().equals(triagedOrderId))
					.map(PatientOrder::getPatientOrderCareTypeId)
					.toList());
		});
	}

	@Test
	public void optimizedPatientOrderListBreaksTiesBeforeEnrichment() {
		IntegrationTestExecutor.runTransactionallyAndForceRollback(app -> {
			Database database = app.getInjector().getInstance(DatabaseProvider.class).getWritableMasterDatabase();
			PatientOrderService service = app.getInjector().getInstance(PatientOrderService.class);
			PatientOrderListFixture fixture = createPatientOrderListFixture(database);
			// PostgreSQL orders UUIDs by unsigned bytes, which matches the order of their canonical strings.
			Comparator<UUID> uuidOrder = Comparator.comparing(UUID::toString);
			LocalDate sharedOrderDate = LocalDate.of(2024, 1, 1);
			List<UUID> orderIds = Stream.of(
					insertPatientOrder(database, fixture, sharedOrderDate, PatientOrderDispositionId.OPEN),
					insertPatientOrder(database, fixture, sharedOrderDate, PatientOrderDispositionId.OPEN),
					insertPatientOrder(database, fixture, sharedOrderDate, PatientOrderDispositionId.OPEN))
					.sorted(uuidOrder).toList();
			UUID triagedOrderId = orderIds.get(2);
			List<UUID> triageGroupIds = Stream.of(UUID.randomUUID(), UUID.randomUUID()).sorted(uuidOrder).toList();
			// Put the first group in the expected sort order last in the insert.
			database.execute("""
					INSERT INTO patient_order_triage_group (
					    patient_order_triage_group_id, patient_order_id, patient_order_care_type_id,
					    patient_order_triage_override_reason_id, patient_order_triage_source_id, account_id
					) VALUES (?, ?, 'SUBCLINICAL', 'NOT_OVERRIDDEN', 'COBALT', ?),
					         (?, ?, 'SPECIALTY', 'NOT_OVERRIDDEN', 'COBALT', ?)
					""", triageGroupIds.get(1), triagedOrderId, fixture.accountId(),
					triageGroupIds.get(0), triagedOrderId, fixture.accountId());

			FindPatientOrdersRequest request = optimizedPatientOrderListRequest(fixture, 1);
			List<UUID> expectedOrderIds = List.of(orderIds.get(0), orderIds.get(1), triagedOrderId, triagedOrderId);
			List<PatientOrder> rows = new ArrayList<>();
			for (int pageNumber = 0; pageNumber < expectedOrderIds.size(); pageNumber++) {
				request.setPageNumber(pageNumber);
				rows.addAll(service.findPatientOrders(request).getResults());
			}
			Assert.assertEquals(expectedOrderIds, rows.stream().map(PatientOrder::getPatientOrderId).toList());
			Assert.assertEquals(List.of(PatientOrderCareTypeId.SPECIALTY, PatientOrderCareTypeId.SUBCLINICAL),
					rows.stream().skip(2).map(PatientOrder::getPatientOrderCareTypeId).toList());
		});
	}

	private static PatientOrderListFixture createPatientOrderListFixture(Database database) {
		UUID accountId = UUID.randomUUID();
		UUID departmentId = UUID.randomUUID();
		UUID importId = UUID.randomUUID();
		String departmentName = "Test Patient Order List " + departmentId;
		database.execute("""
				INSERT INTO institution (institution_id, name) VALUES ('COBALT_IC', 'Cobalt Integrated Care')
				ON CONFLICT (institution_id) DO NOTHING
				""");
		database.execute("""
				INSERT INTO account (account_id, institution_id, role_id, account_source_id, first_name, last_name)
				VALUES (?, 'COBALT_IC', 'ADMINISTRATOR', 'EMAIL_PASSWORD', 'Test', 'Account')
				""", accountId);
		database.execute("""
				INSERT INTO epic_department (epic_department_id, institution_id, department_id, department_id_type, name)
				VALUES (?, 'COBALT_IC', ?, 'INTERNAL', ?)
				""", departmentId, departmentId.toString(), departmentName);
		database.execute("""
				INSERT INTO patient_order_import (patient_order_import_id, patient_order_import_type_id, institution_id, raw_order)
				VALUES (?, 'CSV', 'COBALT_IC', '{}')
				""", importId);
		return new PatientOrderListFixture(accountId, departmentId, importId, "test-mrn-" + importId);
	}

	private static UUID insertPatientOrder(Database database, PatientOrderListFixture fixture, LocalDate orderDate,
														 PatientOrderDispositionId dispositionId) {
		UUID patientOrderId = UUID.randomUUID();
		database.execute("""
				INSERT INTO patient_order (
				    patient_order_id, patient_order_import_id, institution_id, patient_last_name, patient_first_name,
				    patient_mrn, patient_unique_id, patient_unique_id_type, order_id, epic_department_id,
				    order_date, patient_order_disposition_id
				) VALUES (?, ?, 'COBALT_IC', 'Patient', 'Test', ?, ?, 'INTERNAL', ?, ?, ?, ?)
				""", patientOrderId, fixture.importId(), fixture.patientMrn(), fixture.patientMrn(),
				"test-order-" + patientOrderId, fixture.departmentId(), orderDate, dispositionId);
		return patientOrderId;
	}

	private static FindPatientOrdersRequest optimizedPatientOrderListRequest(PatientOrderListFixture fixture, int pageSize) {
		FindPatientOrdersRequest request = new FindPatientOrdersRequest();
		request.setInstitutionId(InstitutionId.COBALT_IC);
		request.setPatientOrdersQueryMode(PatientOrdersQueryMode.OPTIMIZED);
		request.setPatientMrn(fixture.patientMrn());
		request.setPageSize(pageSize);
		return request;
	}

	private static List<UUID> patientOrderIds(FindResult<PatientOrder> result) {
		return result.getResults().stream().map(PatientOrder::getPatientOrderId).toList();
	}

	// A plain class, not a record: the ClassIndex annotation processor fails on nested records
	private static final class PatientOrderListFixture {
		private final UUID accountId;
		private final UUID departmentId;
		private final UUID importId;
		private final String patientMrn;

		private PatientOrderListFixture(UUID accountId, UUID departmentId, UUID importId, String patientMrn) {
			this.accountId = accountId;
			this.departmentId = departmentId;
			this.importId = importId;
			this.patientMrn = patientMrn;
		}

		private UUID accountId() {
			return accountId;
		}

		private UUID departmentId() {
			return departmentId;
		}

		private UUID importId() {
			return importId;
		}

		private String patientMrn() {
			return patientMrn;
		}
	}
}
