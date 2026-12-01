package com.nekkora.platform.admin;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * AGENDAMENTO-001 - o calendario dos agendamentos. A API e a autoridade: a Web so mostra o que este calculo devolve.
 *
 * <p>Regras (secao 4 da missao):
 * <ul>
 *   <li>o horario e a data sao LOCAIS no fuso IANA do agendamento (nunca um deslocamento fixo); o instante e guardado em UTC;</li>
 *   <li>horario local INEXISTENTE (adiantamento do relogio): a ocorrencia daquele dia e pulada e registrada com o motivo
 *       ({@link Slot#nonexistent()}); o instante dela e o do inicio da lacuna, so para identificar a ocorrencia;</li>
 *   <li>horario local REPETIDO (atraso do relogio): uma unica ocorrencia, na primeira correspondencia (o deslocamento anterior);</li>
 *   <li>"uma vez": a data e o horario; depois deles nao ha mais ocorrencia;</li>
 *   <li>"todos os dias" e "dias da semana": a proxima ocorrencia e o proximo horario valido DEPOIS do instante dado.</li>
 * </ul>
 */
public final class ScheduleCalendar {

    private ScheduleCalendar() {
    }

    public enum Recurrence {
        ONCE, DAILY, WEEKLY;

        short code() {
            return (short) (ordinal() + 1);
        }

        static Recurrence of(short code) {
            return values()[code - 1];
        }
    }

    /**
     * A regra de um agendamento. {@code weekdays}: bitmask ISO (1 = segunda ... 64 = domingo), so em WEEKLY; {@code date}: so em
     * ONCE.
     */
    public record Rule(Recurrence recurrence, LocalDate date, int weekdays, LocalTime time, ZoneId zone) {
        public Rule {
            if (recurrence == null || time == null || zone == null) {
                throw new IllegalArgumentException("regra incompleta");
            }
            if ((recurrence == Recurrence.ONCE) != (date != null)) {
                throw new IllegalArgumentException("data so em uma vez");
            }
            if (recurrence == Recurrence.WEEKLY ? weekdays < 1 || weekdays > 127 : weekdays != 0) {
                throw new IllegalArgumentException("dias da semana so em dias da semana");
            }
            if (time.getSecond() != 0 || time.getNano() != 0) {
                throw new IllegalArgumentException("horario em minutos");
            }
        }

        public Set<DayOfWeek> days() {
            EnumSet<DayOfWeek> out = EnumSet.noneOf(DayOfWeek.class);
            for (DayOfWeek d : DayOfWeek.values()) {
                if ((weekdays & bit(d)) != 0) {
                    out.add(d);
                }
            }
            return out;
        }
    }

    /** Bit ISO do dia (segunda = 1 ... domingo = 64). */
    public static int bit(DayOfWeek d) {
        return 1 << (d.getValue() - 1);
    }

    /**
     * Uma ocorrencia prevista. {@code at}: o instante em UTC (para a lacuna, o inicio dela - identifica a ocorrencia pulada);
     * {@code local}: o dia e horario locais pedidos; {@code nonexistent}: o horario local nao existiu naquele dia.
     */
    public record Slot(Instant at, LocalDateTime local, boolean nonexistent) {
    }

    /** A primeira ocorrencia ESTRITAMENTE depois de {@code after}; vazio quando nao ha mais (uma vez, ja passada). */
    public static Optional<Slot> next(Rule rule, Instant after) {
        if (rule.recurrence() == Recurrence.ONCE) {
            Slot s = slot(rule, rule.date());
            return s.at().isAfter(after) ? Optional.of(s) : Optional.empty();
        }
        LocalDate day = after.atZone(rule.zone()).toLocalDate().minusDays(1);
        // no pior caso (um dia da semana so) sao 7 dias; com a lacuna ou a repeticao de horario, mais um
        for (int i = 0; i < 10; i++, day = day.plusDays(1)) {
            if (rule.recurrence() == Recurrence.WEEKLY && (rule.weekdays() & bit(day.getDayOfWeek())) == 0) {
                continue;
            }
            Slot s = slot(rule, day);
            if (s.at().isAfter(after)) {
                return Optional.of(s);
            }
        }
        throw new IllegalStateException("sem ocorrencia em 10 dias (erro de programacao)");
    }

    private static Slot slot(Rule rule, LocalDate day) {
        LocalDateTime local = LocalDateTime.of(day, rule.time());
        ZoneRules rules = rule.zone().getRules();
        if (rules.getValidOffsets(local).isEmpty()) {
            ZoneOffsetTransition gap = rules.getTransition(local);
            return new Slot(gap.getInstant(), local, true);
        }
        // ZonedDateTime.of escolhe o deslocamento ANTERIOR na repeticao: a primeira correspondencia
        return new Slot(ZonedDateTime.of(local, rule.zone()).toInstant(), local, false);
    }

    /** Fuso IANA valido para o calendario (nunca um deslocamento fixo como "UTC-03:00" ou "-03:00"). */
    public static Optional<ZoneId> zone(String id) {
        if (id == null || !id.matches("[A-Za-z][A-Za-z0-9_+/-]{0,63}") || !ZoneId.getAvailableZoneIds().contains(id)) {
            return Optional.empty();
        }
        // "Etc/GMT+3" e afins sao deslocamentos fixos com nome; ficam de fora, como "UTC-3"
        if (id.startsWith("Etc/") || id.startsWith("GMT") || id.startsWith("UTC") || id.equals("UCT") || id.startsWith("SystemV/")) {
            return id.equals("UTC") || id.equals("Etc/UTC") ? Optional.of(ZoneId.of(id)) : Optional.empty();
        }
        return Optional.of(ZoneId.of(id));
    }
}
