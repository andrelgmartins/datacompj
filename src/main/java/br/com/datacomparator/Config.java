package br.com.datacomparator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFCell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

record Config(Endpoint source, Endpoint target, List<Table> tables, Path output,
              int commitEvery, int batchSize, String oracleMode, String oracleAuthentication,
              String oracleConfigDir) {

    record Endpoint(String user, String schema, String dsn) {}
    record Filter(String column, String operator, String value) {}
    record Table(String name, List<String> keys, boolean enabled, List<Filter> filters,
                 List<String> guards) {}

    private static final List<String> FILTER_SUFFIXES = List.of("maior", "menor", "igual");
    private static final List<String> FILTER_OPERATORS = List.of(">", "<", "=");
    private static final String GUARD_COLUMN = "colunas_conferir_destino";

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Z][A-Z0-9_$#]{0,127}");
    static final ObjectMapper JSON = new ObjectMapper();

    static Config read(Path path) throws IOException {
        JsonNode root = JSON.readTree(path.toFile());
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("A configuração deve ser um objeto JSON.");
        }
        Path base = path.toAbsolutePath().normalize().getParent();
        String mode = text(root, "oracle_mode", "thin");
        if (!Set.of("thin", "thick").contains(mode)) {
            throw new IllegalArgumentException("oracle_mode deve ser thin ou thick.");
        }
        String authentication = text(root, "oracle_authentication", "password").toLowerCase(Locale.ROOT);
        if (!Set.of("password", "radius").contains(authentication)) {
            throw new IllegalArgumentException("oracle_authentication deve ser password ou radius.");
        }
        String configDir = text(root, "oracle_config_dir", "");
        if (!configDir.isEmpty()) {
            configDir = base.resolve(configDir).normalize().toString();
        }
        Path workbook = base.resolve(text(root, "workbook", null));
        return new Config(endpoint(root.path("source")), endpoint(root.path("target")),
                tables(workbook, text(root, "workbook_sheet", "Tabelas")),
                base.resolve(text(root, "output_directory", "saida")),
                integer(root, "commit_every_rows", 0, 0),
                integer(root, "fetch_batch_size", 500, 1),
                mode, authentication, configDir);
    }

    private static Endpoint endpoint(JsonNode node) {
        if (!node.isObject()) {
            throw new IllegalArgumentException("Cada conexão deve ser um objeto JSON.");
        }
        if (node.has("password") || node.has("senha")) {
            throw new IllegalArgumentException("Retire a senha do JSON. Ela será pedida no terminal.");
        }
        String user = text(node, "user", null);
        String schema = identifier(text(node, "schema", user));
        if (node.has("dsn")) {
            if (node.has("host") || node.has("port") || node.has("service_name")) {
                throw new IllegalArgumentException("Informe dsn ou host/port/service_name.");
            }
            return new Endpoint(user, schema, text(node, "dsn", null));
        }
        int port = integer(node, "port", 1521, 1);
        if (port > 65535) {
            throw new IllegalArgumentException("port deve estar entre 1 e 65535.");
        }
        String dsn = "%s:%d/%s".formatted(text(node, "host", null), port,
                text(node, "service_name", null));
        return new Endpoint(user, schema, dsn);
    }

    private static List<Table> tables(Path path, String sheetName) throws IOException {
        try (var input = Files.newInputStream(path); var workbook = new XSSFWorkbook(input)) {
            var sheet = workbook.getSheet(sheetName);
            if (sheet == null || sheet.getRow(0) == null) {
                throw new IllegalArgumentException("Aba ausente ou vazia: " + sheetName);
            }
            var headers = new HashMap<String, Integer>();
            for (Cell cell : sheet.getRow(0)) {
                String name = cellText(cell).strip().toLowerCase(Locale.ROOT);
                if (!name.isEmpty() && headers.put(name, cell.getColumnIndex()) != null) {
                    throw new IllegalArgumentException("Cabeçalho repetido: " + name);
                }
            }
            List<String> required = List.of("tabela", "habilitada", "colunas_chave");
            if (!headers.keySet().containsAll(required)) {
                throw new IllegalArgumentException("A planilha precisa dos campos: " + required);
            }

            var result = new ArrayList<Table>();
            var names = new HashSet<String>();
            for (int i = 1; i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null || isBlank(row)) {
                    continue;
                }
                try {
                    String name = identifier(cellText(row.getCell(headers.get("tabela"))));
                    String enabled = cellText(row.getCell(headers.get("habilitada")))
                            .strip().toUpperCase(Locale.ROOT);
                    if (!Set.of("SIM", "NÃO", "NAO").contains(enabled)) {
                        throw new IllegalArgumentException("habilitada deve ser SIM ou NÃO.");
                    }
                    if (!names.add(name)) {
                        throw new IllegalArgumentException("Tabela repetida: " + name);
                    }
                    if (!enabled.equals("SIM")) {
                        result.add(new Table(name, List.of(), false, List.of(), List.of()));
                        continue;
                    }
                    String keyText = cellText(row.getCell(headers.get("colunas_chave")));
                    if (keyText.isBlank()) {
                        throw new IllegalArgumentException("colunas_chave deve ser preenchida quando habilitada é SIM.");
                    }
                    var keys = Arrays.stream(keyText.split(",", -1)).map(Config::identifier).toList();
                    if (new HashSet<>(keys).size() != keys.size()) {
                        throw new IllegalArgumentException("Há colunas repetidas na chave.");
                    }
                    var filters = new ArrayList<Filter>();
                    for (int j = 0; j < FILTER_SUFFIXES.size(); j++) {
                        String suffix = FILTER_SUFFIXES.get(j);
                        String column = optionalCell(row, headers, "coluna_" + suffix);
                        String value = filterCell(row, headers, "valor_" + suffix);
                        if (column.isBlank() && value.isBlank()) {
                            continue;
                        }
                        if (column.isBlank() || value.isBlank()) {
                            throw new IllegalArgumentException(
                                    "Preencha coluna_" + suffix + " e valor_" + suffix + " juntos.");
                        }
                        filters.add(new Filter(identifier(column), FILTER_OPERATORS.get(j), value));
                    }
                    String guardText = optionalCell(row, headers, GUARD_COLUMN);
                    List<String> guards = guardText.isBlank() ? List.of()
                            : Arrays.stream(guardText.split(",", -1)).map(Config::identifier).toList();
                    if (new HashSet<>(guards).size() != guards.size()) {
                        throw new IllegalArgumentException("Há nomes repetidos em " + GUARD_COLUMN + ".");
                    }
                    result.add(new Table(name, keys, true, List.copyOf(filters), guards));
                } catch (IllegalArgumentException error) {
                    throw new IllegalArgumentException("Planilha, linha " + (i + 1) + ": "
                            + error.getMessage(), error);
                }
            }
            if (result.stream().noneMatch(Table::enabled)) {
                throw new IllegalArgumentException("A planilha não contém tabelas habilitadas.");
            }
            return List.copyOf(result);
        }
    }

    private static String optionalCell(Row row, HashMap<String, Integer> headers, String name) {
        Integer index = headers.get(name);
        return index == null ? "" : cellText(row.getCell(index));
    }

    private static String filterCell(Row row, HashMap<String, Integer> headers, String name) {
        Integer index = headers.get(name);
        Cell cell = index == null ? null : row.getCell(index);
        if (cell == null || cell.getCellType() == CellType.BLANK || cell.getCellType() == CellType.STRING) {
            return cellText(cell);
        }
        if (cell instanceof XSSFCell xlsxCell && cell.getCellType() == CellType.NUMERIC
                && !DateUtil.isCellDateFormatted(cell)) {
            return xlsxCell.getRawValue();
        }
        throw new IllegalArgumentException("Preencha " + name + " com um número ou texto, sem fórmula.");
    }

    private static boolean isBlank(Row row) {
        for (Cell cell : row) {
            if (cell.getCellType() != CellType.BLANK) {
                return false;
            }
        }
        return true;
    }

    private static String cellText(Cell cell) {
        if (cell == null || cell.getCellType() == CellType.BLANK) {
            return "";
        }
        if (cell.getCellType() != CellType.STRING) {
            throw new IllegalArgumentException("Use texto na configuração da planilha.");
        }
        return cell.getStringCellValue();
    }

    private static String identifier(String input) {
        String name = input.strip().toUpperCase(Locale.ROOT);
        if (!isUnquotedIdentifier(name)) {
            throw new IllegalArgumentException("Identificador Oracle inválido: " + input);
        }
        return name;
    }

    static boolean isUnquotedIdentifier(String name) {
        return IDENTIFIER.matcher(name).matches();
    }

    private static String text(JsonNode node, String field, String fallback) {
        JsonNode value = node.get(field);
        if ((value == null || value.isNull() && fallback != null && fallback.isEmpty())
                && fallback != null) {
            return fallback;
        }
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            throw new IllegalArgumentException(field + " deve ser um texto preenchido.");
        }
        return value.textValue().strip();
    }

    private static int integer(JsonNode node, String field, int fallback, int minimum) {
        JsonNode value = node.get(field);
        if (value == null) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < minimum) {
            throw new IllegalArgumentException(field + " deve ser um inteiro a partir de " + minimum);
        }
        return value.intValue();
    }
}
