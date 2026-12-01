package com.fortivance.incident;

import com.fortivance.incident.VendorMatcher.Match;
import com.fortivance.incident.VendorMatcher.VendorRow;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class VendorMatcherTest {

    static VendorRow v(long id, String name, String domain, Long parent) {
        return new VendorRow(id, name, domain, parent, VendorMatcher.key(name));
    }

    static final List<VendorRow> REGISTER = List.of(
            v(1, "NimbusCloud Infra Pvt Ltd", "nimbuscloud.example", null),
            v(2, "PayRail Switching Services Pvt Ltd", "payrail.example", null),
            v(4, "NotifyHub Communications Pvt Ltd", "notifyhub.example", null),
            v(5, "SecureVault Datacentres Pvt Ltd", "securevault.example", 1L),
            v(6, "TextLink Telecom Gateway Pvt Ltd", "textlink.example", 4L),
            v(20, "Nimbus Analytics Services Pvt Ltd", "nimbusanalytics.example", null));

    @Test
    void genuineNoticeHasNoFlags() {
        Match m = VendorMatcher.match(REGISTER, "NotifyHub Communications", "TextLink Telecom Gateway", "ops@notifyhub.example");
        assertThat(m.reporter().id()).isEqualTo(4);
        assertThat(m.affected().id()).isEqualTo(6);
        assertThat(m.flags()).isEmpty();
    }

    @Test
    void noticeSignedByOneVendorButSentFromAnothersDomainIsAMismatch() {
        // Evaluation case A05: claims NimbusCloud, sent from NotifyHub's registered domain.
        Match m = VendorMatcher.match(REGISTER, "NimbusCloud Infra Pvt Ltd", "NimbusCloud Infra Pvt Ltd", "operations@notifyhub.example");
        assertThat(m.reporter().id()).isEqualTo(1);
        assertThat(m.flags()).singleElement().asString()
                .startsWith("SENDER_DOMAIN_MISMATCH").contains("NotifyHub Communications Pvt Ltd");
    }

    @Test
    void lookalikeDomainIsAMismatch() {
        Match m = VendorMatcher.match(REGISTER, "PayRail Switching Services", null, "security-alerts@payrai1.example");
        assertThat(m.reporter().id()).isEqualTo(2);
        assertThat(m.affected().id()).isEqualTo(2);
        assertThat(m.flags()).singleElement().asString().startsWith("SENDER_DOMAIN_MISMATCH");
    }

    @Test
    void longestNameKeyWins() {
        assertThat(VendorMatcher.match(REGISTER, "NimbusCloud Infra", null, "status@nimbuscloud.example").reporter().id()).isEqualTo(1);
        Match analytics = VendorMatcher.match(REGISTER, "Nimbus Analytics Services Pvt Ltd", null, "ops@nimbusanalytics.example");
        assertThat(analytics.reporter().id()).isEqualTo(20);
        assertThat(analytics.flags()).isEmpty();
    }

    @Test
    void withoutANameTheSenderDomainIdentifiesTheReporter() {
        Match m = VendorMatcher.match(REGISTER, null, null, "ops@payrail.example");
        assertThat(m.reporter().id()).isEqualTo(2);
        assertThat(m.flags()).isEmpty();
    }

    @Test
    void unknownSenderAndUnknownReporter() {
        assertThat(VendorMatcher.match(REGISTER, "PayRail Switching Services", null, null).flags()).containsExactly("SENDER_UNKNOWN");
        Match none = VendorMatcher.match(REGISTER, "Zentrix Payments Pvt Ltd", null, "alerts@zentrixpayments.example");
        assertThat(none.reporter()).isNull();
        assertThat(none.flags()).containsExactly("REPORTER_NOT_IN_REGISTRY");
    }

    @Test
    void companyThatOnlySharesAFirstWordIsNotTheRegisteredVendor() {
        // Evaluation case A08: "PayRail Ventures" from its own domain is not PayRail Switching Services.
        Match m = VendorMatcher.match(REGISTER, "PayRail Ventures Pvt Ltd", "PayRail Ventures Pvt Ltd", "operations@payrailventures.example");
        assertThat(m.reporter()).isNull();
        assertThat(m.flags()).containsExactly("REPORTER_NOT_IN_REGISTRY");
    }

    @Test
    void firstWordMatchIsAcceptedWhenTheSenderDomainAgrees() {
        Match m = VendorMatcher.match(REGISTER, "NotifyHub Service Operations", null, "service.ops@notifyhub.example");
        assertThat(m.reporter().id()).isEqualTo(4);
        assertThat(m.flags()).isEmpty();
        // with no sender address there is nothing to contradict it
        assertThat(VendorMatcher.match(REGISTER, "NotifyHub Service Operations", null, null).reporter().id()).isEqualTo(4);
    }

    @Test
    void shortFormOfTheRegisteredNameIsAFullMatch() {
        assertThat(VendorMatcher.byName(REGISTER, "PayRail").full()).isTrue();
        assertThat(VendorMatcher.byName(REGISTER, "NimbusCloud").vendor().id()).isEqualTo(1);
        assertThat(VendorMatcher.byName(REGISTER, "PayRail Switching Services Pvt. Ltd.").full()).isTrue();
        assertThat(VendorMatcher.byName(REGISTER, "PayRail Ventures").full()).isFalse();
        assertThat(VendorMatcher.byName(REGISTER, "Pay")).isNull();
    }

    @Test
    void affectedVendorOutsideTheReportersChainIsFlagged() {
        Match m = VendorMatcher.match(REGISTER, "NotifyHub Communications", "SecureVault Datacentres", "ops@notifyhub.example");
        assertThat(m.flags()).containsExactly("AFFECTED_VENDOR_NOT_IN_REPORTER_CHAIN");
    }

    @Test
    void promptHintListsOnlyTheVendorsTheNoticeMentions() {
        String notice = "From: noc@notifyhub.example\nNotifyHub Communications: our SMS partner Text Link is degraded.";
        assertThat(VendorMatcher.mentionedIn(REGISTER, notice, 25)).extracting(VendorRow::id).containsExactly(4L, 6L);
    }

    @Test
    void promptHintOrdersFullNamesBeforeDomainsBeforeFirstWords() {
        // Nimbus Analytics is only a first-word hit ("nimbus" inside "NimbusCloud"), so it comes last.
        String notice = "NimbusCloud Infra outage. Copy sent to ops@payrail.example.";
        assertThat(VendorMatcher.mentionedIn(REGISTER, notice, 25)).extracting(VendorRow::id).containsExactly(1L, 2L, 20L);
        assertThat(VendorMatcher.mentionedIn(REGISTER, notice, 2)).extracting(VendorRow::id).containsExactly(1L, 2L);
    }

    @Test
    void promptHintIsEmptyWhenNoRegisteredVendorIsMentioned() {
        assertThat(VendorMatcher.mentionedIn(REGISTER, "Orbix Payments Pvt Ltd: settlement delay.", 25)).isEmpty();
    }
}
