package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** Partida da API administrativa (sem banco): chave, ambiente e chaves proprias; formato do token por ambiente e instancia. */
class AdminSettingsTest {

    private static final byte[] CLIENT = new byte[32];
    private static final String OWN = "a1:" + Base64.getEncoder().encodeToString(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19,
            20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32});

    @Test
    void desligadaNaoExigeNada() {
        AdminSettings s = AdminSettings.from(false, "", "", "", Map.of());
        assertThat(s.enabled()).isFalse();
        assertThat(s.cipher()).isNull();
    }

    @Test
    void ligadaExigeAmbienteConhecidoEChavesProprias() {
        assertThatThrownBy(() -> AdminSettings.from(true, "", "a1", OWN, Map.of())).hasMessageContaining("NEKKORA_ADMIN_AMBIENTE");
        assertThatThrownBy(() -> AdminSettings.from(true, "homologacao", "a1", OWN, Map.of())).hasMessageContaining("NEKKORA_ADMIN_AMBIENTE");
        assertThatThrownBy(() -> AdminSettings.from(true, "desenvolvimento", "", "", Map.of())).hasMessageContaining("NEKKORA_ADMIN_MFA");
        assertThatThrownBy(() -> AdminSettings.from(true, "desenvolvimento", "a1", "a1:" + Base64.getEncoder().encodeToString(CLIENT),
                Map.of("k1", CLIENT))).hasMessageContaining("nao pode ser igual");
        AdminSettings ok = AdminSettings.from(true, "producao", "a1", OWN, Map.of("k1", CLIENT));
        assertThat(ok.tokenCode()).isEqualTo("prd");
    }

    @Test
    void tokenSoValeNoAmbienteENaInstanciaQueOEmitiram() {
        AdminSettings dev = AdminSettings.from(true, "desenvolvimento", "a1", OWN, Map.of());
        AdminSettings prd = AdminSettings.from(true, "producao", "a1", OWN, Map.of());
        UUID labA = UUID.randomUUID();
        UUID labB = UUID.randomUUID();
        String t = AdminTokens.issue(dev, labA);
        assertThat(t).matches("^nkadm_dev_[0-9a-f]{12}_[A-Za-z0-9_-]{43}$");
        assertThat(AdminTokens.belongsHere(t, dev, labA)).isTrue();
        assertThat(AdminTokens.belongsHere(t, dev, labB)).isFalse();
        assertThat(AdminTokens.belongsHere(t, prd, labA)).isFalse();
        assertThat(AdminTokens.belongsHere(t + "x", dev, labA)).isFalse();
        assertThat(AdminTokens.belongsHere(null, dev, labA)).isFalse();
    }

    @Test
    void codigoDeAtivacao() {
        assertThat(AdminAuthService.normalizeActivation("abcde-fghij-klmno-pqrs2")).isEqualTo("ABCDEFGHIJKLMNOPQRS2");
        assertThat(AdminAuthService.normalizeActivation("ABCDE FGHIJ KLMNO PQRS2")).isEqualTo("ABCDEFGHIJKLMNOPQRS2");
        assertThat(AdminAuthService.normalizeActivation("ABCDE-FGHIJ-KLMNO-PQRS1")).isNull();
        assertThat(AdminAuthService.normalizeActivation("ABCDE")).isNull();
        assertThat(AdminAuthService.normalizeActivation(null)).isNull();
    }
}
