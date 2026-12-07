package kr.ac.pusan.pickle.admin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import kr.ac.pusan.pickle.common.error.ApiException;
import kr.ac.pusan.pickle.common.error.ErrorCodes;
import kr.ac.pusan.pickle.common.error.FieldValidationError;
import kr.ac.pusan.pickle.config.ClockConfig;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Day, organisation and model rows of the daily LLM usage rollup as CSV.
 *
 * <p>Scope resolution and the scope predicate are the usage screen's own
 * ({@link AdminLlmUsageService#resolveScope} and
 * {@link AdminLlmUsageService#scopedParts}), so the file and the screen cannot
 * disagree about which keys an administrator may read.
 *
 * <p>Validation and scope resolution happen in {@link #prepare} before the
 * caller commits any response header, so a rejected request still gets the
 * ordinary problem body. {@link #write} then streams the rows through a
 * server-side cursor and never holds the whole result in memory.
 */
@Service
public class AdminLlmUsageExportService {

    /** Longest inclusive KST day range one export may cover. */
    static final int MAX_DAYS = 366;
    static final int MAX_MODEL_LENGTH = 200;
    static final List<String> HEADER = List.of("day", "org_id", "org_name", "model",
            "requests", "failed", "input_tokens", "output_tokens", "priced_requests",
            "cost_usd");
    /** Columns holding user-supplied text; only these get the formula guard. */
    private static final java.util.Set<Integer> TEXT_COLUMNS = java.util.Set.of(2, 3);

    private static final int FETCH_SIZE = 1_000;

    private final JdbcTemplate jdbcTemplate;
    private final AdminLlmUsageService usageService;
    private final InstitutionLlmQueryAccess institutionQueries;
    private final Clock clock;

    public AdminLlmUsageExportService(JdbcTemplate jdbcTemplate,
            AdminLlmUsageService usageService, InstitutionLlmQueryAccess institutionQueries,
            Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.usageService = usageService;
        this.institutionQueries = institutionQueries;
        this.clock = clock;
    }

    /** Validates the request and fixes the actor's scope; writes nothing. */
    @Transactional(readOnly = true)
    public Export prepare(AuthenticatedUser actor, @Nullable LocalDate from,
            @Nullable LocalDate to, @Nullable UUID orgId, @Nullable UUID workspaceId,
            @Nullable String model) {
        String trimmedModel = model == null || model.isBlank() ? null : model.strip();
        validate(from, to, trimmedModel);
        if (!institutionQueries.observationReader(actor)) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.ACCESS_DENIED,
                    "접근 권한이 없어요", "기관 LLM 관측 업무 권한이 필요해요.");
        }
        AdminLlmUsageService.ScopeContext context =
                usageService.resolveScope(actor, orgId, workspaceId);
        return new Export(context, from, to, trimmedModel);
    }

    /**
     * Streams the header and every row of a prepared export. One repeatable-read
     * transaction keeps the cursor open and the rows consistent with each other.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public long write(Export export, Writer out) {
        AdminLlmUsageService.SqlParts parts =
                usageService.scopedParts(export.context(), "k.org_id", "k.workspace_id");
        List<Object> args = new ArrayList<>();
        args.add(export.from());
        args.add(export.to());
        args.addAll(parts.args());
        String modelClause = "";
        if (export.model() != null) {
            modelClause = " and d.public_model_name = ?";
            args.add(export.model());
        }
        String sql = """
                select d.day,
                       o.public_id as org_public_id,
                       o.name as org_name,
                       d.public_model_name as model_name,
                       sum(d.requests) as requests,
                       sum(d.failed) as failed,
                       sum(d.input_tokens) as input_tokens,
                       sum(d.output_tokens) as output_tokens,
                       sum(d.priced_requests) as priced_requests,
                       sum(d.cost_usd) as cost_usd,
                       bool_and(__MONEY__) as finance_visible
                  from llm_usage_daily d
                  left join llm_api_keys k on k.id = d.key_id
                  left join orgs o on o.id = k.org_id
                 where d.day >= ? and d.day <= ?
                """.replace("__MONEY__", institutionQueries.moneyKeyRows(export.context().actor()))
                + parts.clause() + modelClause + """
                 group by d.day, o.id, o.public_id, o.name, d.public_model_name
                having sum(d.requests) > 0
                 order by d.day, o.id nulls last, d.public_model_name nulls last
                """;
        long[] rows = {0};
        writeRecord(out, HEADER, java.util.Set.of());
        jdbcTemplate.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql);
            // A fetch size inside a transaction makes the PostgreSQL driver read
            // through a cursor instead of buffering the whole result set.
            statement.setFetchSize(FETCH_SIZE);
            for (int i = 0; i < args.size(); i++) {
                statement.setObject(i + 1, args.get(i));
            }
            return statement;
        }, (ResultSet rs) -> {
            boolean finance = rs.getBoolean("finance_visible");
            long priced = rs.getLong("priced_requests");
            BigDecimal cost = rs.getBigDecimal("cost_usd");
            UUID orgPublicId = rs.getObject("org_public_id", UUID.class);
            List<String> record = new ArrayList<>(HEADER.size());
            record.add(rs.getObject("day", LocalDate.class).toString());
            record.add(orgPublicId == null ? "" : orgPublicId.toString());
            record.add(nullToEmpty(rs.getString("org_name")));
            record.add(nullToEmpty(rs.getString("model_name")));
            record.add(Long.toString(rs.getLong("requests")));
            record.add(Long.toString(rs.getLong("failed")));
            record.add(Long.toString(rs.getLong("input_tokens")));
            record.add(Long.toString(rs.getLong("output_tokens")));
            // Blank rather than zero, as on the usage screen: a row the reader may
            // not see money for has no priced count, and a row whose requests were
            // never priced has no amount. A zero would read as nothing spent.
            record.add(finance ? Long.toString(priced) : "");
            record.add(!finance || priced == 0 || cost == null ? ""
                    : cost.stripTrailingZeros().toPlainString());
            writeRecord(out, record, TEXT_COLUMNS);
            rows[0]++;
        });
        try {
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return rows[0];
    }

    private void validate(@Nullable LocalDate from, @Nullable LocalDate to,
            @Nullable String model) {
        List<FieldValidationError> errors = new ArrayList<>();
        LocalDate today = ClockConfig.todayKst(clock);
        if (from == null) {
            errors.add(new FieldValidationError("from", "시작일을 입력해 주세요."));
        }
        if (to == null) {
            errors.add(new FieldValidationError("to", "종료일을 입력해 주세요."));
        } else if (to.isAfter(today)) {
            errors.add(new FieldValidationError("to", "종료일은 오늘(KST)까지 선택할 수 있어요."));
        }
        if (from != null && to != null) {
            if (from.isAfter(to)) {
                errors.add(new FieldValidationError("from", "시작일은 종료일보다 늦을 수 없어요."));
            } else if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) {
                errors.add(new FieldValidationError("to",
                        "내보내기 기간은 최대 " + MAX_DAYS + "일이에요."));
            }
        }
        if (model != null && model.length() > MAX_MODEL_LENGTH) {
            errors.add(new FieldValidationError("model",
                    "모델 이름은 " + MAX_MODEL_LENGTH + "자 이하로 입력해 주세요."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validationFailed(List.copyOf(errors));
        }
    }

    private static void writeRecord(Writer out, List<String> fields,
            java.util.Set<Integer> textColumns) {
        try {
            for (int i = 0; i < fields.size(); i++) {
                if (i > 0) {
                    out.write(',');
                }
                out.write(textColumns.contains(i) ? csvField(fields.get(i))
                        : quoted(fields.get(i)));
            }
            out.write("\r\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * RFC 4180 quoting, plus a leading apostrophe on text a spreadsheet would
     * evaluate as a formula. Organisation and model names are user-supplied.
     */
    static String csvField(String value) {
        String field = value;
        if (!field.isEmpty() && "=+-@\t\r".indexOf(field.charAt(0)) >= 0) {
            field = "'" + field;
        }
        return quoted(field);
    }

    /**
     * RFC 4180 quoting alone. Numbers, dates and identifiers are server-made; a
     * negative amount must stay a number in a spreadsheet, not become text.
     */
    static String quoted(String field) {
        if (field.indexOf(',') >= 0 || field.indexOf('"') >= 0
                || field.indexOf('\n') >= 0 || field.indexOf('\r') >= 0) {
            return '"' + field.replace("\"", "\"\"") + '"';
        }
        return field;
    }

    private static String nullToEmpty(@Nullable String value) {
        return value == null ? "" : value;
    }

    /** A validated export whose scope was fixed when it was prepared. */
    record Export(AdminLlmUsageService.ScopeContext context, LocalDate from,
            LocalDate to, @Nullable String model) {
    }
}
