package de.champonthis.ghs.server.performance;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class PerformanceReport {

	record Result(String scenario, String setup, long durationNanos, long[] latencies) {

		int operations() {
			return latencies.length;
		}

		double throughput() {
			return durationNanos > 0 ? operations() / (durationNanos / 1e9) : 0;
		}

		double percentile(double percentile) {
			if (latencies.length == 0) {
				return 0;
			}
			long[] sorted = latencies.clone();
			Arrays.sort(sorted);
			int index = (int) Math.ceil(percentile / 100 * sorted.length) - 1;
			return sorted[Math.max(0, Math.min(index, sorted.length - 1))] / 1e6;
		}
	}

	private static final List<Result> results = Collections.synchronizedList(new ArrayList<>());

	private PerformanceReport() {
	}

	static void add(String scenario, String setup, long durationNanos, long[] latencies) {
		Result result = new Result(scenario, setup, durationNanos, latencies);
		results.add(result);
		System.out.println("[performance] " + row(result));
	}

	static void write(Path file) throws IOException {
		Runtime runtime = Runtime.getRuntime();
		StringBuilder report = new StringBuilder();
		report.append("# GHS server performance\n\n");
		report.append(String.format(Locale.ROOT, "%s, Java %s, %d cores, %d MB max heap%n%n",
				LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME), System.getProperty("java.version"),
				runtime.availableProcessors(), runtime.maxMemory() / (1024 * 1024)));
		report.append("Server and clients share one JVM, compare results only between runs on the same machine.\n\n");
		report.append("| Scenario | Setup | Ops | Ops/s | p50 ms | p95 ms | p99 ms | max ms |\n");
		report.append("|---|---|---:|---:|---:|---:|---:|---:|\n");
		synchronized (results) {
			for (Result result : results) {
				report.append("| ").append(row(result)).append(" |\n");
			}
		}
		Files.createDirectories(file.getParent());
		Files.writeString(file, report.toString(), StandardCharsets.UTF_8);
		System.out.println("[performance] report written to " + file.toAbsolutePath());
	}

	private static String row(Result result) {
		return String.format(Locale.ROOT, "%s | %s | %d | %.1f | %.2f | %.2f | %.2f | %.2f", result.scenario(),
				result.setup(), result.operations(), result.throughput(), result.percentile(50),
				result.percentile(95), result.percentile(99), result.percentile(100));
	}

}
