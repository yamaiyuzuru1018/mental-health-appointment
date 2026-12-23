package demo;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class HealthApplication {
    private static final Set<String> ANSWERS = Set.of("A", "B", "C", "D");
    private static final List<String> SLOTS = List.of("09:00", "10:00", "11:00", "14:00", "15:00", "16:00");
    private static final Map<String, List<String>> COLUMNS = Map.of(
        "categories", List.of("name"),
        "questions", List.of("category_id", "prompt", "option_a", "option_b", "option_c", "option_d", "correct_option"),
        "papers", List.of("title", "description"),
        "doctors", List.of("name", "specialty", "introduction"),
        "articles", List.of("category_id", "title", "content")
    );
    private final JdbcTemplate db;

    public HealthApplication(JdbcTemplate db) { this.db = db; }
    public static void main(String[] args) { SpringApplication.run(HealthApplication.class, args); }

    @GetMapping("/{module}")
    List<Map<String, Object>> list(@PathVariable String module) {
        columns(module);
        return db.queryForList("SELECT * FROM " + module + " ORDER BY id DESC");
    }

    @PostMapping("/{module}")
    @ResponseStatus(HttpStatus.CREATED)
    void create(@PathVariable String module, @RequestBody Map<String, Object> input) {
        var fields = columns(module);
        String marks = String.join(",", Collections.nCopies(fields.size(), "?"));
        db.update("INSERT INTO " + module + " (" + String.join(",", fields) + ") VALUES (" + marks + ")",
            values(fields, input).toArray());
    }

    @PutMapping("/{module}/{id}")
    void edit(@PathVariable String module, @PathVariable long id, @RequestBody Map<String, Object> input) {
        var fields = columns(module);
        var args = values(fields, input);
        args.add(id);
        String assignments = String.join(",", fields.stream().map(field -> field + "=?").toList());
        affected(db.update("UPDATE " + module + " SET " + assignments + " WHERE id=?", args.toArray()));
    }

    @DeleteMapping("/{module}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String module, @PathVariable long id) {
        columns(module);
        affected(db.update("DELETE FROM " + module + " WHERE id=?", id));
    }

    record Link(long questionId) {}
    record Test(String nickname, Map<Long, String> answers) {}
    record Booking(long doctorId, String nickname, String visitOn, String slot) {}
    record Feedback(String nickname, String content) {}
    record Reply(String reply) {}

    @GetMapping("/papers/{id}/questions")
    List<Map<String, Object>> paperQuestions(@PathVariable long id) {
        exists("papers", id);
        return db.queryForList("""
            SELECT q.id,q.prompt,q.option_a,q.option_b,q.option_c,q.option_d
            FROM paper_questions p JOIN questions q ON q.id=p.question_id
            WHERE p.paper_id=? ORDER BY p.id
            """, id);
    }

    @PostMapping("/papers/{id}/questions")
    @ResponseStatus(HttpStatus.CREATED)
    void addQuestion(@PathVariable long id, @RequestBody Link input) {
        db.update("INSERT INTO paper_questions (paper_id,question_id) VALUES (?,?)", id, input.questionId());
    }

    @DeleteMapping("/papers/{id}/questions/{question}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeQuestion(@PathVariable long id, @PathVariable long question) {
        affected(db.update("DELETE FROM paper_questions WHERE paper_id=? AND question_id=?", id, question));
    }

    @PostMapping("/papers/{id}/submit")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Integer> submit(@PathVariable long id, @RequestBody Test input) {
        String nickname = required(input.nickname(), "昵称", 80);
        exists("papers", id);
        var expected = db.queryForList("""
            SELECT q.id,q.correct_option FROM paper_questions p JOIN questions q ON q.id=p.question_id
            WHERE p.paper_id=?
            """, id);
        if (expected.isEmpty()) throw error(HttpStatus.CONFLICT, "试卷还没有题目");
        if (input.answers() == null || input.answers().size() != expected.size()) {
            throw error(HttpStatus.BAD_REQUEST, "请完成试卷中的全部题目");
        }
        int score = 0;
        for (var question : expected) {
            String answer = input.answers().get(((Number) question.get("id")).longValue());
            if (answer == null || !ANSWERS.contains(answer)) throw error(HttpStatus.BAD_REQUEST, "答题内容无效，请重新打开试卷");
            if (answer.equals(question.get("correct_option"))) score++;
        }
        db.update("INSERT INTO attempts (nickname,paper_id,score,total) VALUES (?,?,?,?)", nickname, id, score, expected.size());
        return Map.of("score", score, "total", expected.size());
    }

    @GetMapping("/attempts")
    List<Map<String, Object>> attempts(@RequestParam String nickname) {
        return db.queryForList("""
            SELECT a.*,p.title FROM attempts a JOIN papers p ON p.id=a.paper_id
            WHERE a.nickname=? ORDER BY a.id DESC
            """, required(nickname, "昵称", 80));
    }

    @GetMapping("/slots")
    List<String> slots() { return SLOTS; }

    @GetMapping("/appointments")
    List<Map<String, Object>> appointments(@RequestParam String nickname) {
        return db.queryForList("""
            SELECT a.*, d.name FROM appointments a JOIN doctors d ON d.id=a.doctor_id
            WHERE a.nickname=? ORDER BY a.id DESC
            """, required(nickname, "昵称", 80));
    }

    @PostMapping("/appointments")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public void book(@RequestBody Booking input) {
        String nickname = required(input.nickname(), "昵称", 80);
        LocalDate day = date(input.visitOn());
        if (day.isBefore(LocalDate.now())) throw error(HttpStatus.BAD_REQUEST, "请选择今天或之后的日期");
        if (input.slot() == null || !SLOTS.contains(input.slot())) throw error(HttpStatus.BAD_REQUEST, "请选择有效时段");
        if (db.queryForList("SELECT id FROM doctors WHERE id=? FOR UPDATE", input.doctorId()).isEmpty()) {
            throw error(HttpStatus.NOT_FOUND, "医生不存在");
        }
        if (db.queryForObject("""
            SELECT COUNT(*) FROM appointments WHERE doctor_id=? AND visit_on=? AND slot=? AND status<>'CANCELLED'
            """, Long.class, input.doctorId(), day, input.slot()) > 0) {
            throw error(HttpStatus.CONFLICT, "该医生的时段已被预约");
        }
        db.update("INSERT INTO appointments (doctor_id,nickname,visit_on,slot) VALUES (?,?,?,?)",
            input.doctorId(), nickname, day, input.slot());
    }

    @PostMapping("/appointments/{id}/{action}")
    void endBooking(@PathVariable long id, @PathVariable String action, @RequestParam String nickname) {
        String state = switch (action) {
            case "cancel" -> "CANCELLED";
            case "complete" -> "COMPLETED";
            default -> throw error(HttpStatus.NOT_FOUND, "操作不存在");
        };
        if (db.update("UPDATE appointments SET status=? WHERE id=? AND nickname=? AND status='BOOKED'",
            state, id, required(nickname, "昵称", 80)) == 0) {
            throw error(HttpStatus.CONFLICT, "预约不存在、不属于当前昵称或已处理");
        }
    }

    @GetMapping("/feedback")
    List<Map<String, Object>> feedback() { return db.queryForList("SELECT * FROM feedback ORDER BY id DESC"); }

    @PostMapping("/feedback")
    @ResponseStatus(HttpStatus.CREATED)
    void addFeedback(@RequestBody Feedback input) {
        db.update("INSERT INTO feedback (nickname,content) VALUES (?,?)",
            required(input.nickname(), "昵称", 80), required(input.content(), "反馈内容", 1000));
    }

    @PostMapping("/feedback/{id}/reply")
    void reply(@PathVariable long id, @RequestBody Reply input) {
        affected(db.update("UPDATE feedback SET reply=? WHERE id=?", required(input.reply(), "回复", 1000), id));
    }

    private List<String> columns(String module) {
        var result = COLUMNS.get(module);
        if (result == null) throw error(HttpStatus.NOT_FOUND, "模块不存在");
        return result;
    }

    private ArrayList<Object> values(List<String> columns, Map<String, Object> input) {
        var result = new ArrayList<Object>();
        for (String column : columns) {
            Object value = input.get(column);
            if (column.equals("category_id")) {
                try {
                    long id = Long.parseLong(String.valueOf(value));
                    if (id > 0) { result.add(id); continue; }
                } catch (NumberFormatException ignored) {}
                throw error(HttpStatus.BAD_REQUEST, "请选择分类");
            }
            if (column.equals("correct_option")) {
                if (!(value instanceof String option) || !ANSWERS.contains(option)) {
                    throw error(HttpStatus.BAD_REQUEST, "请选择正确选项");
                }
                result.add(value);
                continue;
            }
            int limit = switch (column) {
                case "name" -> 120;
                case "title", "specialty" -> 150;
                case "prompt" -> 500;
                case "content" -> 6000;
                case "description", "introduction" -> 1000;
                default -> 300;
            };
            result.add(required(value, column, limit));
        }
        return result;
    }

    private LocalDate date(String value) {
        try {
            LocalDate day = LocalDate.parse(value == null ? "" : value);
            if (day.getYear() >= 1000 && day.getYear() <= 9999) return day;
        } catch (DateTimeParseException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "日期格式无效");
    }

    private String required(Object value, String label, int limit) {
        if (value instanceof String text && !text.isBlank() && text.strip().length() <= limit) return text.strip();
        throw error(HttpStatus.BAD_REQUEST, label + "长度应在 1 到 " + limit + " 之间");
    }

    private void exists(String module, long id) {
        if (db.queryForList("SELECT id FROM " + module + " WHERE id=?", id).isEmpty()) affected(0);
    }

    private void affected(int result) {
        if (result == 0) throw error(HttpStatus.NOT_FOUND, "记录不存在");
    }

    private ResponseStatusException error(HttpStatus status, String reason) { return new ResponseStatusException(status, reason); }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> problem(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error", failure.getReason()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict() { return Map.of("error", "名称或试题重复、关联资料不存在，或记录仍被引用"); }
}
