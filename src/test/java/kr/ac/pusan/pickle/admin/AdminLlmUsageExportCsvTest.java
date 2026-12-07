package kr.ac.pusan.pickle.admin;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** CSV field encoding for the administrator LLM usage export. */
class AdminLlmUsageExportCsvTest {

    @Test
    void plainFieldsPassThroughUnchanged() {
        assertThat(AdminLlmUsageExportService.csvField("")).isEmpty();
        assertThat(AdminLlmUsageExportService.csvField("부산대학교")).isEqualTo("부산대학교");
        assertThat(AdminLlmUsageExportService.csvField("vendor/model:free"))
                .isEqualTo("vendor/model:free");
    }

    @Test
    void separatorsQuotesAndLineBreaksAreQuoted() {
        assertThat(AdminLlmUsageExportService.csvField("a,b")).isEqualTo("\"a,b\"");
        assertThat(AdminLlmUsageExportService.csvField("say \"hi\""))
                .isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(AdminLlmUsageExportService.csvField("line\nbreak"))
                .isEqualTo("\"line\nbreak\"");
        assertThat(AdminLlmUsageExportService.csvField("cr\rhere"))
                .isEqualTo("\"cr\rhere\"");
    }

    @Test
    void formulaLeadersAreNeutralisedBeforeQuoting() {
        assertThat(AdminLlmUsageExportService.csvField("=1+1")).isEqualTo("'=1+1");
        assertThat(AdminLlmUsageExportService.csvField("+cmd")).isEqualTo("'+cmd");
        assertThat(AdminLlmUsageExportService.csvField("-2")).isEqualTo("'-2");
        assertThat(AdminLlmUsageExportService.csvField("@SUM(A1)")).isEqualTo("'@SUM(A1)");
        assertThat(AdminLlmUsageExportService.csvField("\tx")).isEqualTo("'\tx");
        assertThat(AdminLlmUsageExportService.csvField("=A1,B1"))
                .isEqualTo("\"'=A1,B1\"");
        assertThat(AdminLlmUsageExportService.csvField("a=b")).isEqualTo("a=b");
    }

    @Test
    void serverMadeNumbersAreQuotedButNeverGuarded() {
        assertThat(AdminLlmUsageExportService.quoted("-0.5")).isEqualTo("-0.5");
        assertThat(AdminLlmUsageExportService.quoted("1,5")).isEqualTo("\"1,5\"");
    }
}
