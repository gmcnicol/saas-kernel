package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class TestClasspathTests {
    @Test void checksTheLaunchEvenWhenBothClasspathPropertiesAgree() throws IOException {
        assertTrue(TestClasspath.measure().matches("[0-9a-f]{64}"));
        String original = System.getProperty("java.class.path");
        String forged = "." + File.pathSeparator + original;
        try {
            System.setProperty("java.class.path", forged);
            System.setProperty("surefire.test.class.path", forged);
            assertThrows(IOException.class, TestClasspath::measure);
        } finally {
            System.setProperty("java.class.path", original);
            System.setProperty("surefire.test.class.path", original);
        }
    }
}
