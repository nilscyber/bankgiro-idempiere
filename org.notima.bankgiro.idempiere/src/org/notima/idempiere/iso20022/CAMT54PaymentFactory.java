package org.notima.idempiere.iso20022;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.SortedMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.swing.JOptionPane;
import javax.xml.bind.JAXBContext;
import javax.xml.bind.Unmarshaller;

import org.adempiere.exceptions.AdempiereException;
import org.compiere.model.MBPartner;
import org.compiere.model.MBankAccount;
import org.compiere.model.MCurrency;
import org.compiere.model.MDocType;
import org.compiere.model.MInvoice;
import org.compiere.model.MOrder;
import org.compiere.model.MPayment;
import org.compiere.model.Query;
import org.compiere.process.DocAction;
import org.compiere.util.Env;
import org.compiere.util.Ini;
import org.compiere.util.Trx;
import org.notima.bankgiro.adempiere.PaymentExtendedRecord;
import org.notima.bankgiro.adempiere.PluginRegistry;
import org.notima.bankgiro.adempiere.model.MLBSettings;
import org.notima.bg.lb.LbPayment;

import iso.std.iso._20022.tech.xsd.camt_054_001.AccountIdentification4Choice;
import iso.std.iso._20022.tech.xsd.camt_054_001.AccountNotification2;
import iso.std.iso._20022.tech.xsd.camt_054_001.AccountSchemeName1Choice;
import iso.std.iso._20022.tech.xsd.camt_054_001.ActiveOrHistoricCurrencyAndAmount;
import iso.std.iso._20022.tech.xsd.camt_054_001.AmountAndCurrencyExchange3;
import iso.std.iso._20022.tech.xsd.camt_054_001.AmountAndCurrencyExchangeDetails3;
import iso.std.iso._20022.tech.xsd.camt_054_001.BankToCustomerDebitCreditNotificationV02;
import iso.std.iso._20022.tech.xsd.camt_054_001.CashAccount16;
import iso.std.iso._20022.tech.xsd.camt_054_001.CashAccount20;
import iso.std.iso._20022.tech.xsd.camt_054_001.CreditDebitCode;
import iso.std.iso._20022.tech.xsd.camt_054_001.DateAndDateTimeChoice;
import iso.std.iso._20022.tech.xsd.camt_054_001.DocumentCAMT54;
import iso.std.iso._20022.tech.xsd.camt_054_001.EntryDetails1;
import iso.std.iso._20022.tech.xsd.camt_054_001.EntryTransaction2;
import iso.std.iso._20022.tech.xsd.camt_054_001.GenericAccountIdentification1;
import iso.std.iso._20022.tech.xsd.camt_054_001.PartyIdentification32;
import iso.std.iso._20022.tech.xsd.camt_054_001.ProprietaryReference1;
import iso.std.iso._20022.tech.xsd.camt_054_001.ReferredDocumentInformation3;
import iso.std.iso._20022.tech.xsd.camt_054_001.ReportEntry2;
import iso.std.iso._20022.tech.xsd.camt_054_001.StructuredRemittanceInformation7;
import iso.std.iso._20022.tech.xsd.camt_054_001.TransactionParty2;

/**
 * Reads CAMT-54 (camt.054.001.02) files with incoming payments.
 *
 * Ported from the idempiere-3.1 branch (org.jfree.util.Log replaced with
 * CLogger, message prefix constant moved to Iso20022Settings).
 */
public class CAMT54PaymentFactory {

	private Iso20022PaymentFactory				paymentFactory;
	private List<PaymentExtendedRecord> result = new ArrayList<PaymentExtendedRecord>();
	boolean receivablesOnly = false;
	private SortedMap<String, MLBSettings> lbSettings;
	private MLBSettings msgPrefix;
	private MBankAccount ba = null;
	private String	msgPrefixStr;
	private String	trxName;
	private DocumentCAMT54 document = new DocumentCAMT54();
	private CreditDebitCode crDbCode;
	private DateAndDateTimeChoice dte;
	private boolean realtimeEntry;
	private int skippedExisting = 0;
	/** Orders that got a prepayment earlier in this file */
	private Set<Integer> prepaidOrders = new HashSet<Integer>();

	private File f;

	public CAMT54PaymentFactory(Iso20022PaymentFactory pf) {
		paymentFactory = pf;
	}


	/**
	 * Initializes the file reading. If the file format is wrong, false is returned.
	 *
	 * @return
	 */
	public boolean initFileReading() throws Exception {

		f = paymentFactory.getFile();

		paymentFactory.getLogger().fine("Reading file " + f.getAbsolutePath());


		// Get message id prefix
		lbSettings = PluginRegistry.registry
				.getLbSettings();
		msgPrefix = lbSettings
				.get(Iso20022Settings.ISO20022_MSGPREFIX);
		if (msgPrefix == null)
			throw new Exception(
					"No ISO Message prefix configured. Check LB-settings");
		msgPrefixStr = msgPrefix.getName();

		// Correct for Handelsbanken sending files in non UTF-8 format
		Charset cs = Charset.forName("UTF-8");
		// SEB sends the files with a UTF-8 BOM, which the XML parser refuses
		// when it arrives as a character ("content is not allowed in prolog"),
		// so skip it if present.
		PushbackReader reader = new PushbackReader(new InputStreamReader(
				new FileInputStream(f), cs), 1);
		int firstChar = reader.read();
		if (firstChar != 0xFEFF && firstChar != -1) {
			reader.unread(firstChar);
		}

		try {
			JAXBContext contextObj = JAXBContext.newInstance(DocumentCAMT54.class);
			Unmarshaller marshallerObj = contextObj.createUnmarshaller();
			document = (DocumentCAMT54) marshallerObj.unmarshal(reader);
			reader.close();
		} catch (javax.xml.bind.UnmarshalException eu) {
			paymentFactory.getLogger().info(eu.getMessage());
			reader.close();
			return false;
		}

		return true;

	}

	/**
	 * Returns true if this file notifies about debits (our outgoing payments)
	 * rather than credits (incoming customer payments). SEB marks the group
	 * header with /DEBT/ or /CRED/.
	 */
	public boolean isDebitNotification() {
		String addtlInf = document.getBkToCstmrDbtCdtNtfctn().getGrpHdr()!=null
				? document.getBkToCstmrDbtCdtNtfctn().getGrpHdr().getAddtlInf() : null;
		if (addtlInf!=null) {
			if (addtlInf.contains("DEBT")) return true;
			if (addtlInf.contains("CRED")) return false;
		}
		// Fallback: look at the first entry
		for (AccountNotification2 s : document.getBkToCstmrDbtCdtNtfctn().getNtfctn()) {
			for (ReportEntry2 e : s.getNtry()) {
				return CreditDebitCode.DBIT.equals(e.getCdtDbtInd());
			}
		}
		return false;
	}

	/**
	 * Reconciles a debit notification: our payments to vendors, created with
	 * the outbound PAIN flow. Modeled on CreateLbPayments: each structured
	 * remittance block (one per vendor invoice, matching the outbound
	 * bucketing) is matched to the vendor invoice via its reference (OCR /
	 * BPDocumentNo / our document no), an AP payment is created against it
	 * inside the transaction and the invoice's LbStatus is set to PAID.
	 * Unmatched blocks become records without payment in the not-processed
	 * list - no unknown-payer payments are ever created.
	 */
	public List<PaymentExtendedRecord> createDebitPayments(Properties props) throws Exception {

		String localTrxName = Trx.createTrxName();
		Trx trx = Trx.get(localTrxName, true);
		trx.start();

		List<PaymentExtendedRecord> records = new ArrayList<PaymentExtendedRecord>();
		List<MPayment> paymentsToProcess = new ArrayList<MPayment>();
		Properties ctx = Env.getCtx();

		try {

			for (AccountNotification2 s : document.getBkToCstmrDbtCdtNtfctn().getNtfctn()) {

				ba = lookupBankAccount(s.getAcct());
				paymentFactory.setBankAccount(ba);

				for (ReportEntry2 e : s.getNtry()) {

					if (CreditDebitCode.CRDT.equals(e.getCdtDbtInd())) {
						paymentFactory.getLogger().warning(
								"Credit entry " + e.getNtryRef() + " in a debit notification - skipped.");
						continue;
					}

					dte = e.getBookgDt()!=null ? e.getBookgDt() : e.getValDt();
					Date trxDate = dte.getDt().toGregorianCalendar().getTime();
					paymentFactory.setTrxDate(trxDate);

					for (EntryDetails1 det : e.getNtryDtls()) {
						for (EntryTransaction2 ee : det.getTxDtls()) {
							processDebitTransaction(ee, trxDate, ctx, localTrxName,
									records, paymentsToProcess);
						}
					}
				}
			}

			// The same safety valve as the standard flow: if most of the file
			// could not be matched, save nothing. Records that can never
			// match (no or free-text reference) don't count against the ratio.
			boolean disableDryRunCheck = props!=null
					&& "Y".equals(props.getProperty(org.notima.bankgiro.adempiere.HeadlessPaymentPlugin.DISABLE_DRY_RUN_CHECK));
			int notProcessed = 0;
			int processed = 0;
			for (PaymentExtendedRecord r : records) {
				if (r.getAdempierePayment()!=null) processed++;
				else if (!r.isNoMatchExpected()) notProcessed++;
			}
			if (!disableDryRunCheck && processed < notProcessed && (processed + notProcessed) > 2) {
				if (Ini.isClient()) {
					JOptionPane.showMessageDialog(null,
							"The number of payments to process is smaller than the number of not processed payments. Setting to dry run (nothing is saved)");
				}
				paymentFactory.setDryRun(true);
			}

			if (!paymentFactory.isDryRun()) {
				createDraftsForUnmatched(ctx, records, localTrxName);
				trx.commit();
			} else {
				trx.rollback();
				for (PaymentExtendedRecord r : records) {
					r.setProcessed(true);
				}
			}

		} catch (Exception ex) {
			trx.rollback();
			trx.close();
			throw ex;
		}

		// Complete the matched payments after the successful commit
		if (!paymentFactory.isDryRun()) {
			trx.start();
			for (MPayment pmt : paymentsToProcess) {
				try {
					if (pmt.processIt(DocAction.ACTION_Complete)) {
						pmt.saveEx(localTrxName);
					}
				} catch (Exception ee) {
					paymentFactory.getLogger().warning(
							"Could not complete payment " + pmt.getDocumentNo() + " : " + ee.getMessage());
				}
			}
			trx.commit();
		}
		trx.close();

		for (PaymentExtendedRecord r : records) {
			if (r.getAdempierePayment()==null) {
				paymentFactory.addNotProcessed(r);
			}
		}

		return records;
	}

	private void processDebitTransaction(EntryTransaction2 ee, Date trxDate, Properties ctx,
			String localTrxName, List<PaymentExtendedRecord> records, List<MPayment> paymentsToProcess) {

		String cdtrName = null;
		if (ee.getRltdPties()!=null && ee.getRltdPties().getCdtr()!=null) {
			cdtrName = ee.getRltdPties().getCdtr().getNm();
		}
		String endToEndId = ee.getRefs()!=null ? ee.getRefs().getEndToEndId() : null;
		String txCcy = ee.getAmtDtls().getTxAmt().getAmt().getCcy();

		List<StructuredRemittanceInformation7> strds =
				ee.getRmtInf()!=null ? ee.getRmtInf().getStrd() : null;

		if (strds==null || strds.isEmpty()) {
			// No references at all (bank charges, manual transfers): report
			// only, never guess.
			PaymentExtendedRecord rec = newDebitRecord(cdtrName, txCcy, trxDate);
			rec.setOrderSum(ee.getAmtDtls().getTxAmt().getAmt().getValue().doubleValue());
			String ustrd = (ee.getRmtInf()!=null && !ee.getRmtInf().getUstrd().isEmpty())
					? ee.getRmtInf().getUstrd().get(0) : endToEndId;
			rec.setDescription((cdtrName!=null ? cdtrName + " : " : "") + (ustrd!=null ? ustrd : ""));
			rec.setNoMatchExpected(true);
			records.add(rec);
			return;
		}

		for (StructuredRemittanceInformation7 r : strds) {

			boolean isOcr = isOCRReference(r);
			String ref = cleanReference(
					r.getCdtrRefInf()!=null && r.getCdtrRefInf().getRef()!=null
						? r.getCdtrRefInf().getRef()
						: (!r.getRfrdDocInf().isEmpty() ? r.getRfrdDocInf().get(0).getNb() : null));

			BigDecimal amount = null;
			if (r.getRfrdDocAmt()!=null) {
				if (r.getRfrdDocAmt().getRmtdAmt()!=null) {
					amount = r.getRfrdDocAmt().getRmtdAmt().getValue();
				} else if (r.getRfrdDocAmt().getCdtNoteAmt()!=null) {
					amount = r.getRfrdDocAmt().getCdtNoteAmt().getValue().negate();
				}
			}
			// A single remittance block without its own amount covers the
			// whole transaction (trade-in payouts carry only a UETR line).
			if (amount==null && strds.size()==1) {
				amount = ee.getAmtDtls().getTxAmt().getAmt().getValue();
			}

			PaymentExtendedRecord rec = newDebitRecord(cdtrName, txCcy, trxDate);
			if (amount!=null) rec.setOrderSum(amount.doubleValue());
			rec.setBpInvoiceNo(ref);
			// Without a structured reference the free-text line is the only
			// description there is (trade-in payouts, expenses).
			String descRef = ref;
			if (descRef==null && ee.getRmtInf()!=null && !ee.getRmtInf().getUstrd().isEmpty()) {
				descRef = ee.getRmtInf().getUstrd().get(0);
			}
			rec.setDescription((cdtrName!=null ? cdtrName + " : " : "") + (descRef!=null ? descRef : ""));

			// Free-text references ("Utlagg punktering", "Avser inbyte ...")
			// are manual expense payments - expected not to match.
			if (ref==null || amount==null || ref.indexOf(' ')>=0) {
				rec.setNoMatchExpected(true);
			}

			MInvoice invoice = (ref!=null && amount!=null)
					? matchVendorInvoice(ctx, ref, endToEndId, amount, localTrxName) : null;

			if (invoice==null) {
				records.add(rec);
				continue;
			}

			try {
				double amt = Math.round(amount.doubleValue()*100)/100.0;

				invoice.set_ValueOfColumn("LbStatus",
						Integer.valueOf(org.notima.bankgiro.adempiere.LbPaymentRow.PAYSTATUS_PAID));
				invoice.saveEx(localTrxName);
				rec.setInvoice(invoice);
				rec.setInvoiceNo(invoice.getDocumentNo());
				rec.setBPartner(new MBPartner(ctx, invoice.getC_BPartner_ID(), localTrxName));

				MPayment payment = new MPayment(ctx, 0, localTrxName);
				payment.set_ValueOfColumn("AD_Client_ID", Integer.valueOf(paymentFactory.getClientId()));
				payment.setAD_Org_ID(paymentFactory.getOrgId());
				payment.setC_DocType_ID(false);		// AP Payment
				payment.setC_BankAccount_ID(ba.get_ID());
				payment.setC_BPartner_ID(invoice.getC_BPartner_ID());
				payment.setC_Currency_ID(MCurrency.get(ctx, txCcy).get_ID());
				if (isOcr && ref!=null) {
					payment.set_CustomColumn("OCR", ref);
				}
				payment.setTenderType(org.notima.bankgiro.adempiere.BGPaymentModelValidator.TENDERTYPE_Bankgiro);
				payment.setDescription((cdtrName!=null ? cdtrName + " : " : "") + (ref!=null ? ref : ""));
				payment.setDateAcct(new Timestamp(trxDate.getTime()));
				payment.setDateTrx(new Timestamp(trxDate.getTime()));
				payment.setAmount(payment.getC_Currency_ID(), new BigDecimal(Double.toString(amt)));
				payment.setC_Invoice_ID(invoice.get_ID());
				payment.set_CustomColumn("IsOCR", invoice.get_Value("IsOCR"));
				double openAmount = invoice.getOpenAmt().doubleValue();
				double pmtDiff = openAmount - amt;
				if (pmtDiff!=0) {
					if (Math.abs(pmtDiff) > paymentFactory.getAmountThreshold()) {
						payment.setOverUnderAmt(new BigDecimal(Double.toString(pmtDiff)));
					} else {
						payment.setDiscountAmt(new BigDecimal(Double.toString(pmtDiff)));
					}
				}
				payment.setIsApproved(true);
				payment.saveEx(localTrxName);
				rec.setAdempierePayment(payment);
				rec.setBPartnerIdentified(true);

				if (paymentFactory.isAutoCompleteEnabled() && !payment.isOverUnderPayment()) {
					paymentsToProcess.add(payment);
				}
			} catch (Exception ex) {
				paymentFactory.getLogger().warning("Could not create payment for "
						+ (cdtrName!=null ? cdtrName : "?") + " ref " + ref + ": " + ex.getMessage());
				rec.setAdempierePayment(null);
			}

			records.add(rec);
		}
	}

	/**
	 * Every unmatched debit transaction gets a draft AP payment, mirroring the
	 * receivables flow's unknown-payer drafts (economy request 2026-10-08):
	 * the payment is prefilled with bank account, amount, currency, date and
	 * description and left in Drafted status for manual completion, instead of
	 * only appearing in the not-processed report. Typical cases: EUR payments,
	 * ambiguous same-amount invoices, customer credits paid out, bank charges.
	 * The business partner is matched on the counterparty name when that gives
	 * exactly one hit, otherwise the unknown payer partner is used. The record
	 * stays in the not-processed report with the draft's document number
	 * appended, so nothing silently disappears. Runs inside the same
	 * transaction as the matched payments: a dry run never creates drafts.
	 */
	private void createDraftsForUnmatched(Properties ctx, List<PaymentExtendedRecord> records, String trxName) {

		for (PaymentExtendedRecord rec : records) {
			if (rec.getAdempierePayment()!=null) continue;
			if (rec.getBankAccountPtr()==null || rec.getTrxDate()==null) continue;
			double amt = Math.round(rec.getOrderSum()*100)/100.0;
			if (amt==0) continue;
			try {
				MPayment payment = new MPayment(ctx, 0, trxName);
				payment.set_ValueOfColumn("AD_Client_ID", Integer.valueOf(paymentFactory.getClientId()));
				payment.setAD_Org_ID(paymentFactory.getOrgId());
				payment.setC_DocType_ID(false);		// AP Payment
				payment.setIsReceipt(false);
				payment.setC_BankAccount_ID(rec.getBankAccountPtr().get_ID());
				int bpId = matchBPartnerByName(ctx, rec.getName(), trxName);
				payment.setC_BPartner_ID(bpId>0 ? bpId : paymentFactory.getUnknownBPartnerId());
				payment.setC_Currency_ID(MCurrency.get(ctx, rec.getCurrency()).get_ID());
				payment.setC_ConversionType_ID(114);	// Spot
				payment.setTenderType(org.notima.bankgiro.adempiere.BGPaymentModelValidator.TENDERTYPE_Bankgiro);
				payment.setDescription(rec.getDescription());
				payment.setDateAcct(new Timestamp(rec.getTrxDate().getTime()));
				payment.setDateTrx(new Timestamp(rec.getTrxDate().getTime()));
				payment.setAmount(payment.getC_Currency_ID(), new BigDecimal(Double.toString(amt)));
				payment.saveEx(trxName);
				rec.setDescription((rec.getDescription()!=null ? rec.getDescription() + " " : "")
						+ "[utkast " + payment.getDocumentNo() + "]");
			} catch (Exception ex) {
				paymentFactory.getLogger().warning("Could not create draft payment for "
						+ (rec.getName()!=null ? rec.getName() : "?") + ": " + ex.getMessage());
			}
		}
	}

	/**
	 * Returns the business partner whose name equals the counterparty name,
	 * but only when the match is unambiguous.
	 */
	private int matchBPartnerByName(Properties ctx, String name, String trxName) {
		if (name==null || name.trim().length()==0) return 0;
		List<MBPartner> hits = new Query(ctx, MBPartner.Table_Name,
				"AD_Client_ID=? AND IsActive='Y' AND UPPER(TRIM(Name))=UPPER(?)", trxName)
				.setParameters(new Object[]{ Env.getAD_Client_ID(ctx), name.trim() })
				.list();
		return hits.size()==1 ? hits.get(0).get_ID() : 0;
	}

	private PaymentExtendedRecord newDebitRecord(String cdtrName, String ccy, Date trxDate) {
		PaymentExtendedRecord rec = new PaymentExtendedRecord();
		rec.setBankAccountPtr(ba);
		rec.setName(cdtrName);
		rec.setCurrency(ccy);
		rec.setTrxDate(trxDate);
		LbPayment lbPayment = new LbPayment();
		lbPayment.setDstName(cdtrName);
		rec.setTransaction(lbPayment);
		return rec;
	}

	/**
	 * Finds the vendor invoice a remittance block refers to. The reference is
	 * the vendor's own invoice number (BPDocumentNo), the OCR, or - via the
	 * transaction's EndToEndId - our document number. Ambiguities are resolved
	 * by preferring invoices in transit (LbStatus=2) and matching open amount;
	 * if still ambiguous, no match is returned.
	 */
	private MInvoice matchVendorInvoice(Properties ctx, String ref, String endToEndId,
			BigDecimal amount, String localTrxName) {

		List<MInvoice> candidates = new Query(ctx, MInvoice.Table_Name,
				"AD_Client_ID=? AND IsSoTrx='N' AND DocStatus IN ('CO','CL') AND IsPaid='N'"
				+ " AND (OCR=? OR BPDocumentNo=? OR DocumentNo=? OR DocumentNo=?)",
				localTrxName)
				.setParameters(new Object[]{ Env.getAD_Client_ID(ctx), ref, ref, ref,
						endToEndId!=null ? endToEndId : ref })
				.list();

		if (candidates.isEmpty()) return null;
		if (candidates.size()==1) return candidates.get(0);

		List<MInvoice> inTransit = new ArrayList<MInvoice>();
		for (MInvoice iv : candidates) {
			Object st = iv.get_Value("LbStatus");
			if (st!=null && ((Number)st).intValue()==org.notima.bankgiro.adempiere.LbPaymentRow.PAYSTATUS_INTRANSIT) {
				inTransit.add(iv);
			}
		}
		if (inTransit.size()==1) return inTransit.get(0);

		List<MInvoice> pool = inTransit.isEmpty() ? candidates : inTransit;
		MInvoice amountMatch = null;
		for (MInvoice iv : pool) {
			if (Math.abs(iv.getOpenAmt().doubleValue() - amount.doubleValue()) < 0.01) {
				if (amountMatch!=null) return null;	// still ambiguous
				amountMatch = iv;
			}
		}
		return amountMatch;
	}

	public List<PaymentExtendedRecord> getSourcePayments(Properties props)
			throws Exception {

		if (props!=null && props.containsKey(Iso20022PaymentFactory.PROP_RECEIVABLES_ONLY) && props.get(Iso20022PaymentFactory.PROP_RECEIVABLES_ONLY)!=null) {
			receivablesOnly = true;
		}
		prepaidOrders.clear();


		// Get BankToCustomerStatement (can be many accounts)
		BankToCustomerDebitCreditNotificationV02 cct = document.getBkToCstmrDbtCdtNtfctn();

		// Get statement entries (one per bank account to be reconciled)
		List<AccountNotification2> statements = cct.getNtfctn();

		for (AccountNotification2 s : statements) {

			// Get bank account
			CashAccount20 acct = s.getAcct();
			ba = lookupBankAccount(acct);
			paymentFactory.setBankAccount(ba);

			// Entry count
			int entryCount = 0;

			// Get a list of entries
			List<ReportEntry2> entries = s.getNtry();
			for (ReportEntry2 e : entries) {
				entryCount++;
				try {
					processReportEntry(e);
				} catch (Exception ee) {
					paymentFactory.getLogger().warning("Can't process entry " + entryCount + " : " + ee.getMessage());
					ee.printStackTrace();
				}

			}
		}

		return result;
	}

	private void processReportEntry(ReportEntry2 e) {


		// Get indicator (debit = outgoing payments) / credit = incoming
		// payments
		crDbCode = e.getCdtDbtInd();

		// Swish transactions arrive as real-time credit transfers (bank
		// transaction code family RRCT).
		realtimeEntry = e.getBkTxCd()!=null && e.getBkTxCd().getDomn()!=null
				&& e.getBkTxCd().getDomn().getFmly()!=null
				&& "RRCT".equals(e.getBkTxCd().getDomn().getFmly().getCd());

		// Get book date
		dte = e.getBookgDt();
		if (dte==null) {
			dte = e.getValDt();
		}

		// Get entry details
		List<EntryDetails1> lst = e.getNtryDtls();

		// Process outgoing payments

		for (EntryDetails1 det : lst) {

			List<EntryTransaction2> entList = det.getTxDtls();

			for (EntryTransaction2 ee : entList) {

				processEntryTransaction(ee);

			}

		} // End of processing outgoing payments

	}

	private void setAmountFromTransaction(PaymentExtendedRecord rec, EntryTransaction2 ee) {

		AmountAndCurrencyExchange3 aace = ee.getAmtDtls();
		AmountAndCurrencyExchangeDetails3 aaced = aace
				.getTxAmt();
		ActiveOrHistoricCurrencyAndAmount amount = aaced
				.getAmt();

		rec.setCurrency(amount.getCcy());
		rec.setOrderSum(amount.getValue().doubleValue());

	}

	/**
	 * How the reference of one transaction was resolved.
	 */
	private static class Resolution {
		/** Our invoice number, or a structured reference we could not match */
		String invoiceNo;
		/** Our order number */
		String orderNo;
		/**
		 * Creditor reference (SCOR) kept as the payment reference. Only for
		 * references of our own: PaymentFactory takes a second record with
		 * the same payment reference for the same payment.
		 */
		String paymentReference;
		/** Nothing of ours to match on - kept out of the dry-run ratio */
		boolean noMatchExpected;
		/** Payment of a whole sales order that is not invoiced yet: completed on the order */
		boolean prepaidOrder;
		/** The sales invoice the reference identifies */
		MInvoice invoice;
		/** The payer, when known although no single invoice is */
		MBPartner bpartner;
		/** Invoices to split the transaction over, one record each */
		List<MInvoice> split;
		/** Payment description; null = the reference itself */
		String description;
		/** How the reference was found, for the log */
		String how;
	}

	/** Longest remittance text copied to the payment description */
	private static final int MAX_DESCRIPTION_LENGTH = 140;

	/** A number inside free text that can be one of our document numbers */
	private static final Pattern DIGIT_RUN = Pattern.compile("(?<![0-9])[0-9]{6,20}(?![0-9])");

	/**
	 * True when the EndToEndId of the transaction is a reference of our own.
	 * That holds for Swish (our order number) and for everything that is not
	 * an incoming payment. For other incoming payments EndToEndId is the
	 * PAYER's reference: SEB passes it on since the 2026 payment
	 * infrastructure change ("NOTPROVIDED", the payer's voucher number and
	 * so on), and our invoice number is in the remittance information.
	 */
	private boolean hasOwnEndToEndId(EntryTransaction2 ee) {
		if (ee.getRefs()==null || ee.getRefs().getEndToEndId()==null) return false;
		return realtimeEntry || !CreditDebitCode.CRDT.equals(crDbCode);
	}

	/**
	 * Works out what a transaction pays.
	 *
	 * Our own EndToEndId (see hasOwnEndToEndId) is taken as it is. For
	 * every other incoming payment the remittance information decides, in
	 * this order:
	 *
	 * 1. a structured reference that is one of our sales invoices,
	 * 2. our invoice numbers anywhere in the remittance information,
	 *    including the unstructured lines - a single invoice, or several
	 *    plain invoices whose totals add up to the paid amount (split into
	 *    one record each),
	 * 3. a sales order with that number and exactly the paid amount (a
	 *    prepaid order, see setPrepaidOrder),
	 * 4. the payer's EndToEndId, but only as an invoice or order of exactly
	 *    the paid amount,
	 * 5. the first structured reference as it stands. PaymentFactory looks
	 *    it up without the sales filter, which is how a vendor paying out
	 *    one of our purchase credit memos is matched.
	 *
	 * A number only counts as ours when exactly one document carries it.
	 */
	private Resolution resolveReference(EntryTransaction2 ee) {

		Resolution res = new Resolution();
		String e2e = ee.getRefs()!=null ? ee.getRefs().getEndToEndId() : null;

		// Structured references in file order. SEB sends junk in some blocks
		// ("REF MISSING", comma-doubled numbers) with the real reference in
		// a later block or in AddtlRmtInf. Transactions paying several
		// invoices with an amount per block are split before this method is
		// called (see splittableRemittance).
		List<String> structured = new ArrayList<String>();
		List<String> creditorRefs = new ArrayList<String>();
		if (ee.getRmtInf()!=null) {
			for (StructuredRemittanceInformation7 r : ee.getRmtInf().getStrd()) {
				String ref = extractReference(r);
				if (ref==null) continue;
				structured.add(ref);
				if (isOCRReference(r)) creditorRefs.add(ref);
			}
		}

		if (hasOwnEndToEndId(ee) || !CreditDebitCode.CRDT.equals(crDbCode)) {
			// Swish: the number is set as order number as well, which lets
			// the fallback matching in PaymentFactory find the invoice
			// through the order.
			if (e2e!=null) {
				res.invoiceNo = e2e;
				res.orderNo = e2e;
				res.how = "EndToEndId";
			} else if (!structured.isEmpty()) {
				res.invoiceNo = structured.get(0);
				if (creditorRefs.contains(res.invoiceNo)) res.paymentReference = res.invoiceNo;
				res.how = "structured reference";
			} else {
				res.how = "no reference";
			}
			res.noMatchExpected = !isUsableReference(res.invoiceNo);
			res.invoice = findSalesInvoice(res.invoiceNo);
			return res;
		}

		BigDecimal amount = null;
		if (ee.getAmtDtls()!=null && ee.getAmtDtls().getTxAmt()!=null
				&& ee.getAmtDtls().getTxAmt().getAmt()!=null) {
			amount = ee.getAmtDtls().getTxAmt().getAmt().getValue();
		}
		List<String> texts = remittanceTexts(ee);
		String text = joinTexts(texts);

		// From here on the reference is the payer's choice and is not kept
		// as the payment reference. A customer who pays the same invoice or
		// order number twice has made two payments: with a payment reference
		// PaymentFactory would take the second one for the first (same
		// amount) or stop reading the file (another amount).
		for (String ref : structured) {
			MInvoice invoice = findSalesInvoice(ref);
			if (invoice!=null) {
				res.invoiceNo = ref;
				res.invoice = invoice;
				res.how = "structured reference";
				return res;
			}
		}

		// Our invoice numbers anywhere in the remittance information
		List<String> runs = digitRuns(texts);
		List<MInvoice> found = new ArrayList<MInvoice>();
		for (String run : runs) {
			MInvoice invoice = findSalesInvoice(run);
			if (invoice!=null) found.add(invoice);
		}
		if (found.size()==1) {
			res.invoice = found.get(0);
			res.invoiceNo = res.invoice.getDocumentNo();
			res.description = text;
			res.how = "invoice number in the remittance text";
			return res;
		}
		if (found.size()>1) {
			boolean plainInvoices = true;
			boolean samePayer = true;
			BigDecimal total = BigDecimal.ZERO;
			for (MInvoice invoice : found) {
				if (!isPlainInvoice(invoice)) plainInvoices = false;
				if (invoice.getC_BPartner_ID()!=found.get(0).getC_BPartner_ID()) samePayer = false;
				total = total.add(invoice.getGrandTotal());
			}
			if (plainInvoices && amount!=null && total.compareTo(amount)==0) {
				res.split = found;
				res.how = "invoice numbers in the remittance text, split on the invoice totals";
				return res;
			}
			// Invoices netted against credit memos, part payments of several
			// invoices: which invoice gets what is for a human to decide.
			res.noMatchExpected = true;
			res.description = text;
			if (samePayer) {
				res.bpartner = new MBPartner(Env.getCtx(), found.get(0).getC_BPartner_ID(), trxName);
			}
			res.how = found.size() + " invoice numbers in the remittance text, totals differ from the amount";
			return res;
		}

		// A prepaid order
		List<String> candidates = new ArrayList<String>(structured);
		for (String run : runs) {
			if (!candidates.contains(run)) candidates.add(run);
		}
		for (String candidate : candidates) {
			MOrder order = findOrderWithTotal(candidate, amount);
			if (order!=null) {
				res.orderNo = candidate;
				setPrepaidOrder(res, order);
				res.description = text;
				res.how = "sales order with the paid amount";
				return res;
			}
		}

		// The EndToEndId of the payer, only with an exact amount
		if (isUsableReference(e2e) && amount!=null) {
			MInvoice invoice = findSalesInvoice(e2e);
			if (invoice!=null && invoice.getGrandTotal().compareTo(amount)==0) {
				res.invoiceNo = e2e;
				res.invoice = invoice;
				res.description = text;
				res.how = "EndToEndId, invoice with the paid amount";
				return res;
			}
			MOrder order = findOrderWithTotal(e2e, amount);
			if (order!=null) {
				res.orderNo = e2e;
				setPrepaidOrder(res, order);
				res.description = text;
				res.how = "EndToEndId, sales order with the paid amount";
				return res;
			}
		}

		// Nothing of ours. Keep what the payer wrote readable on the draft.
		List<String> all = new ArrayList<String>();
		if (e2e!=null && !"NOTPROVIDED".equalsIgnoreCase(e2e.trim())) all.add(e2e);
		all.addAll(texts);
		res.description = joinTexts(all);
		if (!structured.isEmpty()) {
			res.invoiceNo = structured.get(0);
			res.how = "structured reference, not a sales invoice";
		} else {
			res.noMatchExpected = true;
			res.how = "no reference of ours";
		}
		return res;
	}

	/**
	 * Every piece of remittance information of a transaction in file order:
	 * creditor reference, document numbers and additional information of
	 * each structured block, then the unstructured lines. The UETR tracking
	 * line of the bank is left out (its digit groups are not references).
	 */
	private List<String> remittanceTexts(EntryTransaction2 ee) {
		List<String> texts = new ArrayList<String>();
		if (ee.getRmtInf()==null) return texts;
		for (StructuredRemittanceInformation7 r : ee.getRmtInf().getStrd()) {
			if (r.getCdtrRefInf()!=null && r.getCdtrRefInf().getRef()!=null) {
				texts.add(r.getCdtrRefInf().getRef());
			}
			for (ReferredDocumentInformation3 doc : r.getRfrdDocInf()) {
				if (doc.getNb()!=null) texts.add(doc.getNb());
			}
			for (String addtl : r.getAddtlRmtInf()) {
				if (addtl!=null && !addtl.trim().startsWith("UETR/")) texts.add(addtl);
			}
		}
		for (String ustrd : ee.getRmtInf().getUstrd()) {
			if (ustrd!=null) texts.add(ustrd);
		}
		return texts;
	}

	private String joinTexts(List<String> texts) {
		StringBuilder sb = new StringBuilder();
		for (String text : texts) {
			text = text.trim();
			if (text.length()==0) continue;
			if (sb.length()>0) sb.append(" ");
			sb.append(text);
		}
		return sb.length()>MAX_DESCRIPTION_LENGTH ? sb.substring(0, MAX_DESCRIPTION_LENGTH) : sb.toString();
	}

	/**
	 * The distinct numbers of 6 to 20 digits in the texts, in order of
	 * appearance ("Account witNo.9279677/2026-11-05" gives 9279677).
	 */
	private List<String> digitRuns(List<String> texts) {
		List<String> runs = new ArrayList<String>();
		for (String text : texts) {
			Matcher m = DIGIT_RUN.matcher(text);
			while (m.find()) {
				if (!runs.contains(m.group())) runs.add(m.group());
			}
		}
		return runs;
	}

	/**
	 * The sales invoice with this document number; null when there is none
	 * or when the number is not unique.
	 */
	private MInvoice findSalesInvoice(String documentNo) {
		if (documentNo==null) return null;
		List<MInvoice> invoices = new Query(Env.getCtx(), MInvoice.Table_Name,
				"AD_Client_ID=? AND DocumentNo=? AND IsSoTrx='Y'", trxName)
				.setParameters(new Object[] { Env.getAD_Client_ID(Env.getCtx()), documentNo })
				.list();
		if (invoices.size()>1) {
			paymentFactory.getLogger().warning("Invoice number " + documentNo
					+ " is used by " + invoices.size() + " sales invoices and can't be matched.");
			return null;
		}
		return invoices.isEmpty() ? null : invoices.get(0);
	}

	/** True for an ordinary sales invoice (not a credit memo). */
	private boolean isPlainInvoice(MInvoice invoice) {
		int docTypeId = invoice.getC_DocType_ID()!=0 ? invoice.getC_DocType_ID() : invoice.getC_DocTypeTarget_ID();
		return MDocType.DOCBASETYPE_ARInvoice.equals(MDocType.get(Env.getCtx(), docTypeId).getDocBaseType());
	}

	/**
	 * The order with this document number when exactly one order has it and
	 * it is a sales order, not voided, with exactly this grand total; null
	 * otherwise.
	 */
	private MOrder findOrderWithTotal(String documentNo, BigDecimal amount) {
		if (documentNo==null || amount==null) return null;
		List<MOrder> orders = new Query(Env.getCtx(), MOrder.Table_Name,
				"AD_Client_ID=? AND DocumentNo=?", trxName)
				.setParameters(new Object[] { Env.getAD_Client_ID(Env.getCtx()), documentNo })
				.list();
		if (orders.size()!=1) return null;
		MOrder order = orders.get(0);
		if (!order.isSOTrx()) return null;
		if (DocAction.STATUS_Voided.equals(order.getDocStatus())
				|| DocAction.STATUS_Reversed.equals(order.getDocStatus())) return null;
		return order.getGrandTotal().compareTo(amount)==0 ? order : null;
	}

	/**
	 * Decides what happens with the payment of a whole sales order that has
	 * no invoice to match. The money is in, so the payment is completed on
	 * the order, the way a prepayment is entered by hand; it is allocated
	 * when the order is invoiced. That holds for the first payment of an
	 * order nothing is invoiced on. Anything else can be a double payment
	 * and stays a draft, kept out of the dry-run ratio.
	 */
	private void setPrepaidOrder(Resolution res, MOrder order) {
		res.prepaidOrder = isUnpaidAndNotInvoiced(order);
		res.noMatchExpected = !res.prepaidOrder;
		if (res.prepaidOrder) prepaidOrders.add(order.get_ID());
	}

	/**
	 * True when nothing is invoiced on the order and no payment is
	 * registered on it, in the database or earlier in this file.
	 */
	private boolean isUnpaidAndNotInvoiced(MOrder order) {
		// Completing a payment on an order that waits for its payment
		// processes that order (MPayment.completeIt).
		if (DocAction.STATUS_WaitingPayment.equals(order.getDocStatus())) return false;
		if (prepaidOrders.contains(order.get_ID())) return false;
		Object[] params = new Object[] { order.get_ID() };
		if (new Query(Env.getCtx(), MInvoice.Table_Name,
				"C_Order_ID=? AND DocStatus NOT IN ('VO','RE')", trxName)
				.setParameters(params).match()) return false;
		return !new Query(Env.getCtx(), MPayment.Table_Name,
				"C_Order_ID=? AND DocStatus NOT IN ('VO','RE')", trxName)
				.setParameters(params).match();
	}

	/**
	 * Extracts a usable reference from one structured remittance block: the
	 * document/creditor reference if usable, otherwise a numeric AddtlRmtInf
	 * entry (e.g. Nb="REF MISSING" with the invoice number in AddtlRmtInf).
	 * References are plain invoice document numbers - no check digit is
	 * stripped.
	 */
	private String extractReference(StructuredRemittanceInformation7 r) {
		String ref = cleanReference(Iso20022Helper.getMostLikelyReference(r));
		if (isUsableReference(ref)) return ref;
		for (String addtl : r.getAddtlRmtInf()) {
			String cand = cleanReference(addtl);
			if (isUsableReference(cand)) return cand;
		}
		return null;
	}

	/**
	 * Normalizes a remittance reference: trims, and collapses comma-separated
	 * lists ("9269631,9269631") to a single token - the distinct value when
	 * all tokens are equal, otherwise the first token.
	 */
	private String cleanReference(String ref) {
		if (ref==null) return null;
		ref = ref.trim();
		if (ref.indexOf(',')<0) return ref;
		String first = null;
		boolean allEqual = true;
		for (String token : ref.split(",")) {
			token = token.trim();
			if (token.length()==0) continue;
			if (first==null) {
				first = token;
			} else if (!first.equals(token)) {
				allEqual = false;
			}
		}
		if (first!=null && !allEqual) {
			paymentFactory.getLogger().warning("Multiple references in \"" + ref + "\" - using " + first);
		}
		return first;
	}

	/**
	 * Returns true if the reference looks like something we can match on:
	 * digits only, reasonable length. Filters out junk like "REF MISSING".
	 */
	private boolean isUsableReference(String ref) {
		if (ref==null) return false;
		if (ref.length()<4 || ref.length()>20) return false;
		for (int i=0; i<ref.length(); i++) {
			if (!Character.isDigit(ref.charAt(i))) return false;
		}
		return true;
	}


	private void processEntryTransaction(EntryTransaction2 ee) {

		// One transfer can pay several invoices, each structured remittance
		// block carrying its own reference and amount. Split into one payment
		// record per invoice when every block has both and the amounts sum
		// exactly to the transaction amount; anything else is resolved as a
		// whole (and may still be split on the invoice totals).
		List<StructuredRemittanceInformation7> parts = splittableRemittance(ee);
		if (parts != null) {
			for (StructuredRemittanceInformation7 r : parts) {
				Resolution part = new Resolution();
				part.invoiceNo = extractReference(r);
				// Not for incoming payments: the payer's reference, see
				// resolveReference.
				if (isOCRReference(r) && (realtimeEntry || !CreditDebitCode.CRDT.equals(crDbCode))) {
					part.paymentReference = part.invoiceNo;
				}
				part.invoice = findSalesInvoice(part.invoiceNo);
				part.how = "structured remittance with amounts, split";
				processTransactionPart(ee, part, r.getRfrdDocAmt().getRmtdAmt().getValue());
			}
			return;
		}

		Resolution res = resolveReference(ee);
		if (res.split != null) {
			for (MInvoice invoice : res.split) {
				Resolution part = new Resolution();
				part.invoiceNo = invoice.getDocumentNo();
				part.invoice = invoice;
				part.how = res.how;
				processTransactionPart(ee, part, invoice.getGrandTotal());
			}
			return;
		}

		processTransactionPart(ee, res, null);

	}

	/**
	 * Returns the structured remittance blocks of a transaction that pays
	 * several invoices at once, when it can be safely split: at least two
	 * blocks, every block with a usable reference and a remitted amount in
	 * the transaction currency, no credit notes, and the amounts summing
	 * exactly to the transaction amount. Otherwise null.
	 */
	private List<StructuredRemittanceInformation7> splittableRemittance(EntryTransaction2 ee) {

		if (hasOwnEndToEndId(ee)) return null;
		if (ee.getRmtInf()==null) return null;
		List<StructuredRemittanceInformation7> strds = ee.getRmtInf().getStrd();
		if (strds==null || strds.size()<2) return null;
		if (ee.getAmtDtls()==null || ee.getAmtDtls().getTxAmt()==null) return null;

		ActiveOrHistoricCurrencyAndAmount txAmt = ee.getAmtDtls().getTxAmt().getAmt();
		BigDecimal sum = BigDecimal.ZERO;
		for (StructuredRemittanceInformation7 r : strds) {
			if (extractReference(r)==null) return null;
			if (r.getRfrdDocAmt()==null || r.getRfrdDocAmt().getRmtdAmt()==null
					|| r.getRfrdDocAmt().getRmtdAmt().getValue()==null) return null;
			if (r.getRfrdDocAmt().getCdtNoteAmt()!=null) return null;
			String ccy = r.getRfrdDocAmt().getRmtdAmt().getCcy();
			if (ccy!=null && !ccy.equals(txAmt.getCcy())) return null;
			sum = sum.add(r.getRfrdDocAmt().getRmtdAmt().getValue());
		}
		if (sum.compareTo(txAmt.getValue())!=0) return null;

		return strds;
	}

	/**
	 * Creates one payment record for a transaction, or for one invoice's part
	 * of a multi-invoice transaction (partAmount set).
	 */
	private void processTransactionPart(EntryTransaction2 ee, Resolution res,
			BigDecimal partAmount) {

		TransactionParty2 trp = ee.getRltdPties();
		if (trp==null && res.invoiceNo==null && res.orderNo==null) {
			// Settlements without related parties (card acquirer payouts).
			// They have never produced a payment record: the missing parties
			// used to end the processing of the whole entry with an
			// exception. Skipped on purpose now, the rest of the entry is
			// read.
			paymentFactory.getLogger().info("Skipping transaction without related parties and without a reference of ours"
					+ (res.description!=null && res.description.length()>0 ? " (" + res.description + ")" : ""));
			return;
		}

		// This record is used to comply with previous jasper reports.
		LbPayment lbPayment = new LbPayment();

		PaymentExtendedRecord rec = new PaymentExtendedRecord();
		rec.setBankAccountPtr(ba);

		rec.setInvoiceNo(res.invoiceNo);
		rec.setOrderNo(res.orderNo);
		if (res.paymentReference!=null) {
			rec.setPaymentReference(res.paymentReference);
		}
		ProprietaryReference1 theirRef = ee.getRefs()!=null ? ee.getRefs().getPrtry() : null;
		if (theirRef!=null && partAmount==null) {
			rec.setBpInvoiceNo(theirRef.getRef());
		}

		// Records without anything of ours to match on (aggregator payouts,
		// bank charges, foreign refs) can never match - report them, but keep
		// them out of the dry-run safety-valve ratio.
		rec.setNoMatchExpected(res.noMatchExpected);

		// A prepaid order has no invoice to match. PaymentFactory completes
		// the payment on the order all the same.
		if (res.prepaidOrder) rec.setForceComplete(true);

		if (partAmount != null) {
			rec.setCurrency(ee.getAmtDtls().getTxAmt().getAmt().getCcy());
			rec.setOrderSum(partAmount.doubleValue());
		} else {
			setAmountFromTransaction(rec, ee);
		}

		// Cyberphoto: Swish payments already have a completed payment created
		// at order time (se.cyberphoto.swish.SwishPaymentAddDetails, same bank
		// account, C_Order_ID set), so skip the transaction when that payment
		// exists to avoid creating a duplicate.
		if (realtimeEntry && existingPaymentForOrder(rec)) {
			skippedExisting++;
			return;
		}

		// Check invoice
		MInvoice invoice = res.invoice;

		if (invoice != null) {
			rec.setInvoice(invoice);
			rec.setBPartner(new MBPartner(Env.getCtx(),
					invoice.getC_BPartner_ID(), trxName));
		} else {
			if (res.bpartner != null) {
				rec.setBPartner(res.bpartner);
			}
			if (rec.getInvoiceNo() != null) {
				paymentFactory.getLogger().warning("Can't match invoice " + rec.getInvoiceNo());
			}
		}

		rec.setDescription(res.description!=null && res.description.length()>0
				? res.description : rec.getInvoiceNo());
		rec.setTransaction(lbPayment);

		lbPayment.setAmount(rec.getOrderSum());
		rec.setTrxDate(dte.getDt().toGregorianCalendar()
				.getTime());
		// The last trx date will be trx date for the whole
		// file.
		paymentFactory.setTrxDate(rec.getTrxDate());

		if (trp!=null) {
			PartyIdentification32 pid = trp.getDbtr();
			if (pid!=null) {
				rec.setName(pid.getNm());
				lbPayment.setDstName(pid.getNm());
			}

			CashAccount16 rcptAcct = trp.getCdtrAcct();
			if (rcptAcct!=null) {
				AccountIdentification4Choice acctId = rcptAcct
						.getId();
				String rcptAcctStr;
				String iban = acctId.getIBAN();
				if (iban == null) {

					GenericAccountIdentification1 ai = acctId
							.getOthr();
					rcptAcctStr = ai.getId();

				} else {
					rcptAcctStr = iban;
				}
				rec.setBankAccount(rcptAcctStr);
			}
		}

		paymentFactory.getLogger().info("Transaction " + rec.getOrderSum() + " " + rec.getCurrency()
				+ (rec.getName()!=null ? " from " + rec.getName() : "") + ": " + res.how
				+ (res.invoiceNo!=null ? ", invoice " + res.invoiceNo : "")
				+ (res.orderNo!=null ? ", order " + res.orderNo : "")
				+ (res.prepaidOrder ? ", prepayment of the order" : ""));

		boolean arCreditMemo = false;
		// Check document type
		if (invoice != null) {
			arCreditMemo = MDocType.DOCBASETYPE_ARCreditMemo
					.equalsIgnoreCase(invoice
							.getC_DocType()
							.getDocBaseType());
		}

		// Create payment
		if (!arCreditMemo && !CreditDebitCode.CRDT.equals(crDbCode)) {
			try {
				MPayment pmt = paymentFactory.createPayment(ba, invoice,
						rec.getTrxDate(), false, rec.getOrderSum(),
						rec.getCurrency(), trxName);

				rec.setAdempierePayment(pmt);
			} catch (AdempiereException ae) {
				paymentFactory.getLogger().warning(ae.getMessage() + " invoice " + invoice.getDocumentNo());
				rec.setInvoice(invoice);
			}
		} else {
			// Create the payment later if credit memo
			rec.setInvoice(invoice);
		}

		result.add(rec);

	}


	/**
	 * Matches account information to the account in Adempiere.
	 *
	 * @param acct
	 * @return
	 */
	private MBankAccount lookupBankAccount(CashAccount20 acct) throws Exception {

		MBankAccount ba = null;

		AccountIdentification4Choice acctId = acct.getId();
		String iban = acctId.getIBAN();
		String id = null;
		// Check for iban match
		if (iban != null) {
			ba = new Query(Env.getCtx(), MBankAccount.Table_Name,
					"IBAN=? AND AD_Client_ID=?", null).setParameters(
					new Object[] { iban, Env.getAD_Client_ID(Env.getCtx()) })
					.first();
		}

		if (ba == null) {
			GenericAccountIdentification1 ai = acctId.getOthr();
			id = ai.getId();
			AccountSchemeName1Choice asc = ai.getSchmeNm();
			String schemeName = asc.getCd();

			if ("BBAN".equalsIgnoreCase(schemeName)) {
				ba = new Query(
						Env.getCtx(),
						MBankAccount.Table_Name,
						"translate(concat(bban, accountno), '-., ','')=? AND AD_Client_ID=?",
						null).setParameters(
						new Object[] { id, Env.getAD_Client_ID(Env.getCtx()) })
						.first();
			}

		}

		if (ba == null) {
			throw new Exception(
					"Can't find account " + iban != null ? ("IBAN: " + iban)
							: ("BBAN: " + id));
		}
		return ba;
	}


	/**
	 * Returns the number of transactions skipped because a payment already
	 * existed (Swish payments created at order time).
	 */
	public int getSkippedExistingCount() {
		return skippedExisting;
	}

	/**
	 * Returns true if a completed payment already exists on this bank account
	 * for the order and amount of this transaction.
	 */
	private boolean existingPaymentForOrder(PaymentExtendedRecord rec) {

		if (rec.getOrderNo()==null || rec.getOrderNo().trim().length()==0)
			return false;

		MOrder order = new Query(Env.getCtx(), MOrder.Table_Name,
				"AD_Client_ID=? AND DocumentNo=?", trxName)
				.setParameters(new Object[] {
						Env.getAD_Client_ID(Env.getCtx()), rec.getOrderNo() })
				.first();
		if (order==null)
			return false;

		MPayment existing = new Query(Env.getCtx(), MPayment.Table_Name,
				"C_Order_ID=? AND C_BankAccount_ID=? AND PayAmt=? AND IsReceipt='Y' AND DocStatus IN ('CO','CL')",
				trxName)
				.setParameters(new Object[] { order.get_ID(), ba.get_ID(),
						BigDecimal.valueOf(rec.getOrderSum()) })
				.first();

		if (existing!=null) {
			paymentFactory.getLogger().info("Skipping Swish transaction for order "
					+ rec.getOrderNo() + " (" + rec.getOrderSum() + " " + rec.getCurrency()
					+ "): payment " + existing.getDocumentNo() + " already exists.");
			return true;
		}

		return false;
	}


	private boolean isOCRReference(StructuredRemittanceInformation7 sri) {
		if (sri==null) return false;
		if (sri.getCdtrRefInf()==null) return false;
		if (sri.getCdtrRefInf().getTp()==null) return false;
		if (sri.getCdtrRefInf().getTp().getCdOrPrtry()==null) return false;
		if (sri.getCdtrRefInf().getTp().getCdOrPrtry().getCd()==null) return false;
		if (sri.getCdtrRefInf().getTp().getCdOrPrtry().getCd().name()==null) return false;
		return ("SCOR".equals(sri.getCdtrRefInf().getTp().getCdOrPrtry().getCd().name()));
	}


}
