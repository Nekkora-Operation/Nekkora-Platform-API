package com.nekkora.platform.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

import com.nekkora.platform.admin.ScheduleCalendar.Recurrence;
import com.nekkora.platform.admin.ScheduleCalendar.Rule;
import com.nekkora.platform.admin.ScheduleCalendar.Slot;

/** AGENDAMENTO-001 - o calendario: virada de dia, mes e ano, dias da semana, fuso IANA, lacuna e repeticao de horario. */
class ScheduleCalendarTest {

    private static final ZoneId SP = ZoneId.of("America/Sao_Paulo");
    private static final ZoneId NY = ZoneId.of("America/New_York");

    private static Rule daily(String time, ZoneId zone) {
        return new Rule(Recurrence.DAILY, null, 0, LocalTime.parse(time), zone);
    }

    private static Instant at(String iso) {
        return Instant.parse(iso);
    }

    @Test
    void todosOsDiasViraDiaMesEAnoNoHorarioLocal() {
        // 31/12/2026 23:59 em Sao Paulo (02:59Z de 01/01): a proxima e 01/01/2027 08:30 local = 11:30Z
        Slot s = ScheduleCalendar.next(daily("08:30", SP), at("2027-01-01T02:59:00Z")).orElseThrow();
        assertThat(s.at()).isEqualTo(at("2027-01-01T11:30:00Z"));
        assertThat(s.local()).isEqualTo(LocalDateTime.parse("2027-01-01T08:30"));
        assertThat(s.nonexistent()).isFalse();
        // no proprio horario: a seguinte e no dia seguinte (estritamente depois)
        assertThat(ScheduleCalendar.next(daily("08:30", SP), at("2027-01-01T11:30:00Z")).orElseThrow().at()).isEqualTo(at("2027-01-02T11:30:00Z"));
        // virada de mes: 28/02/2027 depois das 08:30 -> 01/03
        assertThat(ScheduleCalendar.next(daily("08:30", SP), at("2027-02-28T12:00:00Z")).orElseThrow().local())
                .isEqualTo(LocalDateTime.parse("2027-03-01T08:30"));
    }

    @Test
    void diasDaSemanaSoNosDiasEscolhidos() {
        int segQuaSex = ScheduleCalendar.bit(DayOfWeek.MONDAY) | ScheduleCalendar.bit(DayOfWeek.WEDNESDAY) | ScheduleCalendar.bit(DayOfWeek.FRIDAY);
        Rule r = new Rule(Recurrence.WEEKLY, null, segQuaSex, LocalTime.parse("08:30"), SP);
        assertThat(r.days()).containsExactlyInAnyOrder(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY);
        // terca 01/12/2026 -> quarta 02/12; sexta 04/12 depois das 08:30 -> segunda 07/12
        assertThat(ScheduleCalendar.next(r, at("2026-12-01T15:00:00Z")).orElseThrow().local()).isEqualTo(LocalDateTime.parse("2026-12-02T08:30"));
        assertThat(ScheduleCalendar.next(r, at("2026-12-04T12:00:00Z")).orElseThrow().local()).isEqualTo(LocalDateTime.parse("2026-12-07T08:30"));
        // um dia so: no maximo uma semana a frente
        Rule domingo = new Rule(Recurrence.WEEKLY, null, ScheduleCalendar.bit(DayOfWeek.SUNDAY), LocalTime.parse("07:00"), SP);
        assertThat(ScheduleCalendar.next(domingo, at("2026-12-06T10:01:00Z")).orElseThrow().local()).isEqualTo(LocalDateTime.parse("2026-12-13T07:00"));
    }

    @Test
    void umaVezDepoisDoHorarioNaoTemMaisOcorrencia() {
        Rule r = new Rule(Recurrence.ONCE, LocalDate.parse("2026-12-10"), 0, LocalTime.parse("14:00"), SP);
        assertThat(ScheduleCalendar.next(r, at("2026-12-10T16:59:00Z")).orElseThrow().at()).isEqualTo(at("2026-12-10T17:00:00Z"));
        assertThat(ScheduleCalendar.next(r, at("2026-12-10T17:00:00Z"))).isEmpty();
    }

    @Test
    void trocarOFusoMudaOInstanteENaoOHorarioLocal() {
        Instant after = at("2026-12-01T00:00:00Z");
        Slot sp = ScheduleCalendar.next(daily("08:30", SP), after).orElseThrow();
        Slot ny = ScheduleCalendar.next(daily("08:30", NY), after).orElseThrow();
        assertThat(sp.local()).isEqualTo(ny.local());
        assertThat(sp.at()).isEqualTo(at("2026-12-01T11:30:00Z"));
        assertThat(ny.at()).isEqualTo(at("2026-12-01T13:30:00Z"));
    }

    @Test
    void horarioInexistenteNaMudancaDeHorarioEPuladoComOMotivo() {
        // Nova York, 08/03/2026: 02:00 vira 03:00; 02:30 nao existe
        Slot s = ScheduleCalendar.next(daily("02:30", NY), at("2026-03-08T00:00:00Z")).orElseThrow();
        assertThat(s.nonexistent()).isTrue();
        assertThat(s.local()).isEqualTo(LocalDateTime.parse("2026-03-08T02:30"));
        assertThat(s.at()).isEqualTo(at("2026-03-08T07:00:00Z"));
        // a seguinte e normal, no dia seguinte, ja no horario de verao (-04:00)
        Slot depois = ScheduleCalendar.next(daily("02:30", NY), s.at()).orElseThrow();
        assertThat(depois.nonexistent()).isFalse();
        assertThat(depois.at()).isEqualTo(at("2026-03-09T06:30:00Z"));
    }

    @Test
    void horarioRepetidoGeraUmaUnicaOcorrenciaNaPrimeiraCorrespondencia() {
        // Nova York, 01/11/2026: 02:00 volta para 01:00; 01:30 acontece duas vezes (-04:00 e depois -05:00)
        Slot s = ScheduleCalendar.next(daily("01:30", NY), at("2026-11-01T00:00:00Z")).orElseThrow();
        assertThat(s.at()).isEqualTo(at("2026-11-01T05:30:00Z"));
        // depois da primeira, a seguinte NAO e a repeticao (06:30Z), e o dia seguinte
        assertThat(ScheduleCalendar.next(daily("01:30", NY), s.at()).orElseThrow().at()).isEqualTo(at("2026-11-02T06:30:00Z"));
    }

    @Test
    void fusoSoIanaNuncaDeslocamentoFixo() {
        assertThat(ScheduleCalendar.zone("America/Sao_Paulo")).contains(SP);
        assertThat(ScheduleCalendar.zone("UTC")).isPresent();
        assertThat(ScheduleCalendar.zone("UTC-3")).isEmpty();
        assertThat(ScheduleCalendar.zone("-03:00")).isEmpty();
        assertThat(ScheduleCalendar.zone("Etc/GMT+3")).isEmpty();
        assertThat(ScheduleCalendar.zone("America/Nao_Existe")).isEmpty();
        assertThat(ScheduleCalendar.zone(null)).isEmpty();
    }

    @Test
    void regraIncoerenteERecusada() {
        assertThatThrownBy(() -> new Rule(Recurrence.WEEKLY, null, 0, LocalTime.parse("08:00"), SP)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Rule(Recurrence.ONCE, null, 0, LocalTime.parse("08:00"), SP)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Rule(Recurrence.DAILY, null, 0, LocalTime.parse("08:00:30"), SP)).isInstanceOf(IllegalArgumentException.class);
    }
}
