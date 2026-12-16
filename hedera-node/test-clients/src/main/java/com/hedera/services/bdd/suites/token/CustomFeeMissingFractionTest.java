// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.token;

import static com.hedera.services.bdd.junit.TestTags.TOKEN;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnUtils.asId;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenFeeScheduleUpdate;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.FRACTION_DIVIDES_BY_ZERO;

import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.spec.HapiSpec;
import com.hedera.services.bdd.spec.transactions.token.HapiTokenCreate;
import com.hederahashgraph.api.proto.java.CustomFee;
import com.hederahashgraph.api.proto.java.Fraction;
import com.hederahashgraph.api.proto.java.FractionalFee;
import com.hederahashgraph.api.proto.java.RoyaltyFee;
import com.hederahashgraph.api.proto.java.TokenSupplyType;
import com.hederahashgraph.api.proto.java.TokenType;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Checks that a royalty or fractional custom fee without its fraction is rejected as {@code FRACTION_DIVIDES_BY_ZERO},
 * like a fraction with a zero denominator, both on token creation and on a fee schedule update.
 */
@Tag(TOKEN)
public class CustomFeeMissingFractionTest {
    private static final String KEY = "missingFractionKey";
    private static final String COLLECTOR = "missingFractionCollector";
    private static final String TREASURY = "missingFractionTreasury";
    private static final String NFT = "missingFractionNft";
    private static final String FT = "missingFractionFt";

    @HapiTest
    final Stream<DynamicTest> customFeesWithoutFractionAreRejected() {
        return hapiTest(
                newKeyNamed(KEY),
                cryptoCreate(COLLECTOR).balance(ONE_HUNDRED_HBARS),
                cryptoCreate(TREASURY).balance(ONE_HUNDRED_HBARS),
                // Token creation
                nft(NFT + "Unset", royalty(null)).hasKnownStatus(FRACTION_DIVIDES_BY_ZERO),
                ft(FT + "Unset", fractional(null)).hasKnownStatus(FRACTION_DIVIDES_BY_ZERO),
                // Controls: the same tokens with a valid fraction are created
                nft(NFT, royalty(fraction(1, 10))),
                ft(FT, fractional(fraction(1, 10))),
                // Fee schedule update of the tokens just created
                tokenFeeScheduleUpdate(NFT).withCustom(royalty(null)).hasKnownStatus(FRACTION_DIVIDES_BY_ZERO),
                tokenFeeScheduleUpdate(FT).withCustom(fractional(null)).hasKnownStatus(FRACTION_DIVIDES_BY_ZERO),
                tokenFeeScheduleUpdate(NFT).withCustom(royalty(fraction(1, 20))));
    }

    private static HapiTokenCreate nft(final String name, final Function<HapiSpec, CustomFee> fee) {
        return tokenCreate(name)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .supplyType(TokenSupplyType.INFINITE)
                .initialSupply(0)
                .supplyKey(KEY)
                .adminKey(KEY)
                .feeScheduleKey(KEY)
                .treasury(TREASURY)
                .withCustom(fee);
    }

    private static HapiTokenCreate ft(final String name, final Function<HapiSpec, CustomFee> fee) {
        return tokenCreate(name)
                .tokenType(TokenType.FUNGIBLE_COMMON)
                .initialSupply(1_000L)
                .adminKey(KEY)
                .feeScheduleKey(KEY)
                .treasury(TREASURY)
                .withCustom(fee)
                .signedByPayerAnd(TREASURY, KEY, COLLECTOR);
    }

    private static Function<HapiSpec, CustomFee> royalty(@Nullable final Fraction fraction) {
        return spec -> {
            final var royalty = RoyaltyFee.newBuilder();
            if (fraction != null) {
                royalty.setExchangeValueFraction(fraction);
            }
            return CustomFee.newBuilder()
                    .setRoyaltyFee(royalty)
                    .setFeeCollectorAccountId(asId(COLLECTOR, spec))
                    .build();
        };
    }

    private static Function<HapiSpec, CustomFee> fractional(@Nullable final Fraction fraction) {
        return spec -> {
            final var fractional = FractionalFee.newBuilder();
            if (fraction != null) {
                fractional.setFractionalAmount(fraction);
            }
            return CustomFee.newBuilder()
                    .setFractionalFee(fractional)
                    .setFeeCollectorAccountId(asId(COLLECTOR, spec))
                    .build();
        };
    }

    private static Fraction fraction(final long numerator, final long denominator) {
        return Fraction.newBuilder()
                .setNumerator(numerator)
                .setDenominator(denominator)
                .build();
    }
}
