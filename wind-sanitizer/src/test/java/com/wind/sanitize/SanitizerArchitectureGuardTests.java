package com.wind.sanitize;

import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SanitizerArchitectureGuardTests {

    private static final Path CLASSES = Path.of("target", "classes");

    private static final Set<Class<?>> PUBLIC_API = Set.of(WindSanitizer.class, HtmlSanitizePolicy.class);

    @Test
    void testPackageIsNullMarked() {
        assertThat(WindSanitizer.class.getPackage().isAnnotationPresent(NullMarked.class)).isTrue();
    }

    @Test
    void testSinglePackageExposesOnlySanitizerAndPolicy() throws Exception {
        Set<Class<?>> publicTypes = new HashSet<>();
        for (Path file : classFiles()) {
            String relative = CLASSES.relativize(file).toString();
            String name = relative.substring(0, relative.length() - ".class".length());
            Class<?> type = loadClass(name.replace(file.getFileSystem().getSeparator(), "."));
            assertThat(type.getPackageName()).as(name).isEqualTo("com.wind.sanitize");
            if (Modifier.isPublic(type.getModifiers())) {
                publicTypes.add(type);
            }
        }
        assertThat(publicTypes).isEqualTo(PUBLIC_API);
    }

    @Test
    void testPublicSanitizerMethodsHaveNoBooleanParameters() {
        for (Method method : WindSanitizer.class.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers())) {
                assertThat(method.getParameterTypes()).as(method.toGenericString()).doesNotContain(boolean.class, Boolean.class);
            }
        }
    }

    @Test
    void testPublicApiHidesOwaspTypes() {
        for (Class<?> type : PUBLIC_API) {
            assertNoOwaspTypes(type.getDeclaredFields());
            assertNoOwaspTypes(type.getDeclaredMethods());
            assertNoOwaspTypes(type.getDeclaredConstructors());
        }
    }

    @Test
    void testBytecodeHasNoForbiddenDependencies() throws IOException {
        for (Path file : classFiles()) {
            String bytecode = Files.readString(file, StandardCharsets.ISO_8859_1);
            assertThat(bytecode).as(file.toString()).doesNotContain("jakarta/validation/", "com/wind/security/",
                    "org/springframework/security/", "com/wind/mask/", "lombok/", "com/jayway/jsonpath/");
        }
    }

    private static List<Path> classFiles() throws IOException {
        try (var files = Files.walk(CLASSES)) {
            List<Path> classes = files.filter(file -> file.toString().endsWith(".class")).toList();
            assertThat(classes).isNotEmpty();
            return classes;
        }
    }

    private static Class<?> loadClass(String name) throws ClassNotFoundException {
        return Class.forName(name, false, SanitizerArchitectureGuardTests.class.getClassLoader());
    }

    private static void assertNoOwaspTypes(Member[] members) {
        for (Member member : members) {
            if (Modifier.isPublic(member.getModifiers()) || Modifier.isProtected(member.getModifiers())) {
                String signature = switch (member) {
                    case Field field -> field.toGenericString();
                    case Executable executable -> executable.toGenericString();
                    default -> throw new AssertionError(member);
                };
                assertThat(signature).doesNotContain("org.owasp.html.");
            }
        }
    }
}
