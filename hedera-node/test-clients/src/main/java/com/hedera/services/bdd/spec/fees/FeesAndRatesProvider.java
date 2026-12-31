// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.spec.fees;

import static com.hedera.node.app.hapi.utils.fee.FeeConstants.FEE_DIVISOR_FACTOR;
import static com.hedera.services.bdd.spec.HapiPropertySource.asFileString;
import static com.hedera.services.bdd.spec.queries.QueryUtils.answerCostHeader;
import static com.hedera.services.bdd.spec.queries.QueryUtils.answerHeader;
import static com.hedera.services.bdd.spec.transactions.TxnUtils.asTransferList;
import static com.hedera.services.bdd.spec.transactions.TxnUtils.tinyBarsFromTo;
import static com.hedera.services.bdd.spec.transactions.TxnUtils.toReadableString;
import static com.hederahashgraph.api.proto.java.HederaFunctionality.FileGetContents;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.OK;
import static java.util.Objects.requireNonNull;
import static org.hiero.hapi.fees.FeeScheduleUtils.lookupExtraFee;

import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.bdd.junit.hedera.HederaNetwork;
import com.hedera.services.bdd.spec.HapiSpecSetup;
import com.hedera.services.bdd.spec.infrastructure.HapiSpecRegistry;
import com.hedera.services.bdd.spec.keys.KeyFactory;
import com.hedera.services.bdd.spec.keys.SigControl;
import com.hedera.services.bdd.spec.transactions.TxnFactory;
import com.hederahashgraph.api.proto.java.CryptoTransferTransactionBody;
import com.hederahashgraph.api.proto.java.ExchangeRate;
import com.hederahashgraph.api.proto.java.ExchangeRateSet;
import com.hederahashgraph.api.proto.java.FileGetContentsQuery;
import com.hederahashgraph.api.proto.java.FileGetContentsResponse;
import com.hederahashgraph.api.proto.java.FileID;
import com.hederahashgraph.api.proto.java.Key;
import com.hederahashgraph.api.proto.java.Query;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.Transaction;
import com.hederahashgraph.api.proto.java.TransactionID;
import com.hederahashgraph.api.proto.java.TransferList;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.hapi.support.fees.Extra;

public class FeesAndRatesProvider {
    private static final Logger log = LogManager.getLogger(FeesAndRatesProvider.class);

    private static final int NUM_DOWNLOAD_ATTEMPTS = 60;

    public static final BigDecimal USD_DIVISOR = BigDecimal.valueOf(100L);
    public static final BigDecimal HBAR_DIVISOR = BigDecimal.valueOf(100_000_000L);

    private final TxnFactory txns;
    private final KeyFactory keys;
    private final HapiSpecSetup setup;
    private final HapiSpecRegistry registry;

    private static long gasPriceTinycents;
    private static ExchangeRateSet rateSet;
    private final HederaNetwork network;

    public FeesAndRatesProvider(
            @NonNull final TxnFactory txns,
            @NonNull final KeyFactory keys,
            @NonNull final HapiSpecSetup setup,
            @NonNull final HapiSpecRegistry registry,
            @NonNull final HederaNetwork network) {
        this.txns = requireNonNull(txns);
        this.keys = requireNonNull(keys);
        this.setup = requireNonNull(setup);
        this.registry = requireNonNull(registry);
        this.network = requireNonNull(network);
    }

    public void init() throws IOException, ReflectiveOperationException, GeneralSecurityException {
        if (!setup.useFixedFee()) {
            downloadRateSet();
            downloadFeeSchedule();
        }
    }

    public long currentTinybarGasPrice() {
        return toTbWithActiveRates(gasPriceTinycents);
    }

    /**
     * Returns the gas price in thousandths of a tinycent, the unit legacy fee schedules used
     * for the {@code gas} fee component.
     */
    public long gasPriceInThousandthsOfTinycent() {
        return gasPriceTinycents * FEE_DIVISOR_FACTOR;
    }

    public ExchangeRate rates() {
        return activeRates();
    }

    public void updateRateSet(ExchangeRateSet newSet) {
        rateSet = newSet;
        final String message = String.format("Updating rates! Now :: %s", rateSetAsString(newSet));
        log.info(message);
    }

    private ExchangeRate activeRates() {
        boolean useCurrent = Instant.now().getEpochSecond()
                < rateSet.getCurrentRate().getExpirationTime().getSeconds();

        return useCurrent ? rateSet.getCurrentRate() : rateSet.getNextRate();
    }

    public boolean hasRateSet() {
        return rateSet != null;
    }

    private void downloadRateSet() throws IOException, GeneralSecurityException, ReflectiveOperationException {
        long queryFee = lookupDownloadFee(setup.exchangeRatesId());
        FileGetContentsResponse response = downloadWith(queryFee, false, setup.exchangeRatesId());
        byte[] bytes = response.getFileContents().getContents().toByteArray();
        rateSet = ExchangeRateSet.parseFrom(bytes);
        String newSetAsString = rateSetAsString(rateSet);
        final String message = String.format("The exchange rates are :: %s", newSetAsString);
        log.info(message);
    }

    private void downloadFeeSchedule() throws IOException, GeneralSecurityException, ReflectiveOperationException {
        long queryFee = lookupDownloadFee(setup.simpleFeesScheduleId());
        FileGetContentsResponse response = downloadWith(queryFee, false, setup.simpleFeesScheduleId());
        byte[] bytes = response.getFileContents().getContents().toByteArray();
        final org.hiero.hapi.support.fees.FeeSchedule schedule;
        try {
            schedule = org.hiero.hapi.support.fees.FeeSchedule.PROTOBUF.parseStrict(Bytes.wrap(bytes));
        } catch (ParseException e) {
            throw new IllegalStateException("Could not parse simple fee schedule", e);
        }
        final var gasExtra = lookupExtraFee(schedule, Extra.GAS);
        if (gasExtra == null) {
            throw new IllegalStateException("The simple fee schedule is missing the required GAS extra");
        }
        gasPriceTinycents = gasExtra.fee();
        log.info("The simple fee schedule gas price is {} tinycents", gasPriceTinycents);
    }

    private long lookupDownloadFee(FileID fileId)
            throws IOException, GeneralSecurityException, ReflectiveOperationException {
        return downloadWith(0L, true, fileId).getHeader().getCost();
    }

    private FileGetContentsResponse downloadWith(long queryFee, boolean costOnly, FileID fid)
            throws IOException, GeneralSecurityException, ReflectiveOperationException {
        int attemptsLeft = NUM_DOWNLOAD_ATTEMPTS;
        ResponseCodeEnum status;
        FileGetContentsResponse response;
        do {
            // A COST_ANSWER query is free, so it carries no payment
            var payment = costOnly ? Transaction.getDefaultInstance() : defaultPayerSponsored(queryFee);
            var query = downloadQueryWith(payment, costOnly, fid);
            response = network.send(query, FileGetContents, setup.defaultNode()).getFileGetContents();
            status = response.getHeader().getNodeTransactionPrecheckCode();
            if (status != OK) {
                log.warn(
                        "'{}' download attempt paid with {} got status {}; retrying {}...",
                        asFileString(fid),
                        toReadableString(payment),
                        status,
                        attemptsLeft);
                simpleSleep(1);
            }
        } while (status != OK && --attemptsLeft > 0);
        if (status != OK) {
            throw new IllegalStateException(
                    String.format("Could not download '%s' final status %s", asFileString(fid), status));
        }
        return response;
    }

    // Should really be in a utility somewhere, but it doesn't seem to be.
    private void simpleSleep(final int secondsToSleep) {
        if (secondsToSleep <= Byte.MAX_VALUE) {
            try {
                TimeUnit.SECONDS.sleep(secondsToSleep);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Query downloadQueryWith(Transaction payment, boolean costOnly, FileID fileId) {
        FileGetContentsQuery costQuery = FileGetContentsQuery.newBuilder()
                .setHeader(costOnly ? answerCostHeader(payment) : answerHeader(payment))
                .setFileID(fileId)
                .build();
        return Query.newBuilder().setFileGetContents(costQuery).build();
    }

    private Transaction defaultPayerSponsored(long queryFee)
            throws IOException, GeneralSecurityException, ReflectiveOperationException {
        TransferList transfers = asTransferList(tinyBarsFromTo(queryFee, setup.defaultPayer(), setup.defaultNode()));
        CryptoTransferTransactionBody opBody =
                txns.<CryptoTransferTransactionBody, CryptoTransferTransactionBody.Builder>body(
                        CryptoTransferTransactionBody.class, b -> b.setTransfers(transfers));
        Transaction.Builder txnBuilder = txns.getReadyToSign(
                b -> {
                    b.setTransactionID(TransactionID.newBuilder()
                            .mergeFrom(b.getTransactionID())
                            .setAccountID(setup.defaultPayer()));
                    b.setCryptoTransfer(opBody);
                },
                null,
                null);

        final var payerKey = flattenedMaybeList(registry.getKey(setup.defaultPayerName()));
        try {
            return keys.sign(null, txnBuilder, List.of(payerKey), Map.of(payerKey, SigControl.ED25519_ON));
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    private Key flattenedMaybeList(final Key k) {
        if (k.hasKeyList()) {
            return k.getKeyList().getKeys(0);
        } else {
            return k;
        }
    }

    public ExchangeRateSet rateSetWith(int curHbarEquiv, int curCentEquiv) {
        ExchangeRate.Builder curRate =
                rateSet.getCurrentRate().toBuilder().setHbarEquiv(curHbarEquiv).setCentEquiv(curCentEquiv);

        ExchangeRateSet perturbedSet =
                rateSet.toBuilder().setCurrentRate(curRate).build();
        String message = String.format("Computed a new rate set :: %s", rateSetAsString(perturbedSet));
        log.info(message);

        return perturbedSet;
    }

    public ExchangeRateSet rateSetWith(int curHbarEquiv, int curCentEquiv, int nextHbarEquiv, int nextCentEquiv) {
        ExchangeRate.Builder curRate =
                rateSet.getCurrentRate().toBuilder().setHbarEquiv(curHbarEquiv).setCentEquiv(curCentEquiv);

        ExchangeRate.Builder nextRate =
                rateSet.getCurrentRate().toBuilder().setHbarEquiv(nextHbarEquiv).setCentEquiv(nextCentEquiv);

        ExchangeRateSet perturbedSet = rateSet.toBuilder()
                .setCurrentRate(curRate)
                .setNextRate(nextRate)
                .build();
        String message = String.format("Computed a new rate set :: %s", rateSetAsString(perturbedSet));
        log.info(message);

        return perturbedSet;
    }

    public double toUsdWithActiveRates(long tb) {
        return BigDecimal.valueOf(tb)
                .divide(HBAR_DIVISOR)
                .divide(USD_DIVISOR)
                .multiply(BigDecimal.valueOf(activeRates().getCentEquiv()))
                .divide(BigDecimal.valueOf(activeRates().getHbarEquiv()), 5, RoundingMode.HALF_UP)
                .doubleValue();
    }

    public long toTbWithActiveRates(long tc) {
        return tc * activeRates().getHbarEquiv() / activeRates().getCentEquiv();
    }

    public static String rateSetAsString(ExchangeRateSet set) {
        return "[Current hbar/cent equiv "
                + set.getCurrentRate().getHbarEquiv()
                + " <-> "
                + set.getCurrentRate().getCentEquiv()
                + " expiry @ "
                + set.getCurrentRate().getExpirationTime().getSeconds()
                + ", "
                + "Next hbar/cent equiv "
                + set.getNextRate().getHbarEquiv()
                + " <-> "
                + set.getNextRate().getCentEquiv()
                + " expiry @ "
                + set.getNextRate().getExpirationTime().getSeconds()
                + "]";
    }

    public long tinycentGasPrice() {
        return gasPriceTinycents;
    }
}
