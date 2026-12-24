package com.membershipflow.watchlist.support;

import com.membershipflow.MembershipFlowApplication;
import com.membershipflow.watchlist.service.AlertService;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.MySQLContainer;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

public class AlertApp {

    private static final String CHECK_ON_START = "--test.check-on-start";

    private AlertApp() {
    }

    public static void main(String[] args) throws InterruptedException {
        ConfigurableApplicationContext context = run(args);
        if (List.of(args).contains(CHECK_ON_START)) {
            long startedAt = System.nanoTime();
            context.getBean(AlertService.class).checkAndNotify();
            System.out.printf("CHECK_DONE ms=%d%n", (System.nanoTime() - startedAt) / 1_000_000);
        }
        while (true) {
            System.out.printf("PEAK_THREADS %d%n", ManagementFactory.getThreadMXBean().getPeakThreadCount());
            Thread.sleep(1_000);
        }
    }

    public static ConfigurableApplicationContext run(String... args) {
        return new SpringApplicationBuilder(MembershipFlowApplication.class).run(args);
    }

    public static Process forkWithCheckOnStart(Path log, String... args) throws IOException {
        List<String> arguments = new ArrayList<>(List.of(args));
        arguments.add(CHECK_ON_START);
        return fork(log, arguments.toArray(String[]::new));
    }

    public static Process fork(Path log, String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx1g", "-Duser.timezone=" + TimeZone.getDefault().getID(),
                "-cp", System.getProperty("java.class.path"), AlertApp.class.getName()));
        command.addAll(List.of(args));
        File output = log.toFile();
        return new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(output)
                .start();
    }

    public static String[] arguments(MySQLContainer<?> mysql, FakeSmtpServer smtp, String... extra) {
        List<String> arguments = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + mysql.getJdbcUrl(),
                "--spring.datasource.username=" + mysql.getUsername(),
                "--spring.datasource.password=" + mysql.getPassword(),
                "--spring.mail.host=127.0.0.1",
                "--spring.mail.port=" + smtp.port(),
                "--spring.mail.properties.mail.smtp.auth=false",
                "--spring.mail.properties.mail.smtp.starttls.enable=false",
                "--spring.mail.properties.mail.smtp.starttls.required=false",
                "--app.logging.json-file=build/test-logs/alert-app.json",
                "--app.alert.mail.enabled=true",
                "--app.alert.mail.from=alert@example.test",
                "--app.alert.mail.poll-interval=100ms"));
        for (String option : extra) {
            String name = option.substring(0, option.indexOf('=') + 1);
            arguments.removeIf(argument -> argument.startsWith(name));
            arguments.add(option);
        }
        return arguments.toArray(String[]::new);
    }
}
