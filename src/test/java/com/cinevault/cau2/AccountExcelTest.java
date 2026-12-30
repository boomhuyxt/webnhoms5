package com.cinevault.cau2;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.function.Consumer;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AccountExcelTest {
    private static byte[] file(Workbook book, Consumer<Sheet> write) throws IOException {
        try (book; var bytes = new ByteArrayOutputStream()) {
            Sheet page = book.createSheet();
            add(page, 0, "username", "password");
            write.accept(page);
            book.write(bytes);
            return bytes.toByteArray();
        }
    }

    private static void add(Sheet sheet, int index, String name, String password) {
        var row = sheet.createRow(index);
        row.createCell(0).setCellValue(name);
        row.createCell(1).setCellValue(password);
    }

    @Test void templateCanBeFilledInAndWiped() throws IOException {
        byte[] input;
        try (var stream = getClass().getResourceAsStream("/web/mau-tai-khoan.xlsx");
                var workbook = new XSSFWorkbook(stream);
                var out = new ByteArrayOutputStream()) {
            var row = workbook.getSheetAt(0).getRow(1);
            assertEquals("@", row.getCell(1).getCellStyle().getDataFormatString());
            row.getCell(0).setCellValue("  kỹ_thuật01  ");
            row.getCell(1).setCellValue("000123");
            workbook.write(out);
            input = out.toByteArray();
        }
        char[] secret;
        try (var data = AccountExcel.read(input)) {
            assertEquals(1, data.rows().size());
            var row = data.rows().get(0);
            assertEquals("kỹ_thuật01", row.username());
            secret = row.password();
            assertArrayEquals("000123".toCharArray(), secret);
            assertFalse(row.toString().contains("000123"));
        }
        assertArrayEquals(new char[secret.length], secret);
    }

    @Test void acceptsFullNameHeaderWithSpaces() throws IOException {
        byte[] input = file(new XSSFWorkbook(), sheet -> {
            sheet.getRow(0).getCell(0).setCellValue("Họ và tên");
            sheet.getRow(0).getCell(1).setCellValue("Mật khẩu");
            add(sheet, 1, "  Nguyễn Minh Anh  ", "secret123");
        });
        try (var data = AccountExcel.read(input)) {
            assertEquals(1, data.rows().size());
            assertEquals("Nguyễn Minh Anh", data.rows().get(0).username());
            assertArrayEquals("secret123".toCharArray(), data.rows().get(0).password());
        }
    }

    @Test void oldExcelAcceptsVietnameseHeadersAndFormattedNumber() throws IOException {
        byte[] input = file(new HSSFWorkbook(), sheet -> {
            sheet.getRow(0).getCell(0).setCellValue("Tên đăng nhập");
            sheet.getRow(0).getCell(1).setCellValue("Mật khẩu");
            add(sheet, 2, "c001", "secret");
            var number = sheet.getRow(2).getCell(1);
            number.setCellValue(42);
            var style = sheet.getWorkbook().createCellStyle();
            style.setDataFormat(sheet.getWorkbook().createDataFormat().getFormat("000000"));
            number.setCellStyle(style);
            add(sheet, 3, "c002", "  x|ê,7  ");
        });
        try (var data = AccountExcel.read(input)) {
            assertEquals(2, data.rows().size());
            assertEquals(3, data.rows().get(0).line());
            assertArrayEquals("000042".toCharArray(), data.rows().get(0).password());
            assertArrayEquals("  x|ê,7  ".toCharArray(), data.rows().get(1).password());
        }
    }

    @Test void rejectsMalformedFileOrNoAccounts() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> AccountExcel.read(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> AccountExcel.read(new byte[AccountExcel.MAX_BYTES + 1]));
        assertThrows(IllegalArgumentException.class, () -> AccountExcel.read(new byte[]{1,2,3,4,5,6,7,8,9}));
        reject("dòng 2", sheet -> {});
        reject("Dòng 1", sheet -> sheet.getRow(0).getCell(1).setCellValue("Mã NV"));
        reject("trang tính", sheet -> sheet.getWorkbook().createSheet());
    }

    @Test void rejectsDuplicateBlankOrReservedNameAndShowsRow() throws IOException {
        reject("dòng 5", sheet -> {
            add(sheet, 1, "client", "secret");
            add(sheet, 4, " client ", "secret");
        });
        reject("Dòng 2", sheet -> add(sheet, 1, "", "secret"));
        reject("root", sheet -> add(sheet, 1, "Root", "secret"));
        reject("dòng 3", sheet -> add(sheet, 2, "client", ""));
        reject("dòng 3", sheet -> add(sheet, 2, "client", "12345"));
        reject("dòng 3", sheet -> add(sheet, 2, "client", "a".repeat(129)));
    }

    @Test void refusesFormulasDatesAndUnrequestedColumns() throws IOException {
        reject("B2", sheet -> {
            add(sheet, 1, "client", "secret");
            sheet.getRow(1).getCell(1).setCellFormula("123+456");
        });
        reject("dữ liệu ngoài", sheet -> {
            add(sheet, 1, "client", "secret");
            sheet.getRow(1).createCell(2).setCellValue("admin");
        });
        reject("B2", sheet -> {
            add(sheet, 1, "client", "secret");
            var cell = sheet.getRow(1).getCell(1);
            var style = sheet.getWorkbook().createCellStyle();
            style.setDataFormat((short) 14);
            cell.setCellValue(46222);
            cell.setCellStyle(style);
        });
    }

    @Test void refusesOversizedList() throws IOException {
        reject("100", sheet -> {
            for (int i = 1; i <= 101; i++) add(sheet, i, "client" + i, "secret");
        });
    }

    private void reject(String reason, Consumer<Sheet> fill) throws IOException {
        byte[] bytes = file(new XSSFWorkbook(), fill);
        var error = assertThrows(IllegalArgumentException.class, () -> AccountExcel.read(bytes));
        assertTrue(error.getMessage().contains(reason), error.getMessage());
        assertFalse(error.getMessage().contains("secret"));
    }
}
