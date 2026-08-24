package io.quarkus.subway;

import java.io.PrintStream;

class TerminalProgress {

    private static final String BOLD = "\033[1m";
    private static final String RESET = "\033[0m";
    private static final String CYAN = "\033[36m";
    private static final String GREEN = "\033[32m";
    private static final String DIM = "\033[2m";
    private static final String CLEAR_LINE = "\033[2K\r";

    private static final char FILLED = '█';
    private static final char EMPTY = '░';
    private static final int BAR_WIDTH = 30;

    private final PrintStream out;
    private final boolean color;
    private final int termWidth;
    private final long startNanos;
    private long bytesUploaded;
    private long uploadStartNanos;
    private long signingNanos;
    private long negotiateNanos;
    private long uploadNanos;
    private long validateNanos;

    TerminalProgress() {
        this.out = System.out;
        this.color = !System.getenv().containsKey("NO_COLOR")
                && System.console() != null;
        this.termWidth = detectTerminalWidth();
        this.startNanos = System.nanoTime();
    }

    void signing(int count) {
        printStage("Signing", count + " artifacts");
    }

    void onFileSigned(String path, int current, int total) {
        String fileName = path.substring(path.lastIndexOf('/') + 1);
        printOverwrite(label("Signing") + "  " + current + "/" + total + "  " + dim(fileName));
    }

    void signingDone(int count) {
        signingNanos = System.nanoTime() - startNanos;
        String check = color ? GREEN + "✓" + RESET : "done";
        out.println(CLEAR_LINE + label("Signing") + "  " + check + "  " + count + " signatures generated");
    }

    void negotiateDone() {
        negotiateNanos = System.nanoTime() - startNanos - signingNanos;
    }

    void negotiating(String releaseId, int totalArtifacts, int needed) {
        if (needed == totalArtifacts) {
            printStage("Negotiating", totalArtifacts + " artifacts to upload");
        } else if (needed == 0) {
            printStage("Negotiating", "all " + totalArtifacts + " artifacts already uploaded");
        } else {
            printStage("Negotiating", needed + " of " + totalArtifacts + " artifacts to upload"
                    + " (" + (totalArtifacts - needed) + " cached)");
        }
    }

    void onFileUploaded(String path, long size, int current, int total) {
        if (uploadStartNanos == 0) {
            uploadStartNanos = System.nanoTime();
        }
        bytesUploaded += size;
        String fileName = path.substring(path.lastIndexOf('/') + 1);
        String sizeStr = humanSize(bytesUploaded);
        String rateStr = transferRate();

        if (total <= 0) {
            printOverwrite(label("Uploading") + "  " + current + " files  " + sizeStr
                    + "  " + rateStr + "  " + dim(fileName));
            return;
        }

        double pct = (double) current / total;
        int filled = (int) (pct * BAR_WIDTH);

        StringBuilder bar = new StringBuilder();
        if (color) {
            bar.append(GREEN);
        }
        for (int i = 0; i < filled; i++) {
            bar.append(FILLED);
        }
        if (color) {
            bar.append(DIM);
        }
        for (int i = filled; i < BAR_WIDTH; i++) {
            bar.append(EMPTY);
        }
        if (color) {
            bar.append(RESET);
        }

        String counter = String.format("%d/%d", current, total);
        String line = label("Uploading") + "  " + bar + "  " + counter + "  " + sizeStr
                + "  " + rateStr + "  " + dim(fileName);
        printOverwrite(line);
    }

    private String transferRate() {
        long elapsedNanos = System.nanoTime() - uploadStartNanos;
        if (elapsedNanos <= 0) {
            return "";
        }
        double seconds = elapsedNanos / 1_000_000_000.0;
        double bytesPerSecond = bytesUploaded / seconds;
        return humanSize((long) bytesPerSecond) + "/s";
    }

    void uploadComplete(int fileCount) {
        uploadNanos = System.nanoTime() - startNanos - signingNanos - negotiateNanos;
        out.println();
    }

    void validating() {
        printOverwrite(label("Validating") + "  ...");
    }

    void onValidationProgress(String phase, int current, int total, String name) {
        String stageName = switch (phase) {
            case "parse" -> "Parsing POMs";
            case "signature" -> "Checking sigs";
            default -> "Checking deps";
        };
        String shortName = name;
        if (shortName.length() > 40) {
            shortName = shortName.substring(shortName.length() - 40);
        }

        if (total <= 0) {
            printOverwrite(label("Validating") + "  " + stageName + "  " + current + "  " + dim(shortName));
            return;
        }

        double pct = (double) current / total;
        int filled = (int) (pct * BAR_WIDTH);

        StringBuilder bar = new StringBuilder();
        if (color) {
            bar.append(GREEN);
        }
        for (int i = 0; i < filled; i++) {
            bar.append(FILLED);
        }
        if (color) {
            bar.append(DIM);
        }
        for (int i = filled; i < BAR_WIDTH; i++) {
            bar.append(EMPTY);
        }
        if (color) {
            bar.append(RESET);
        }

        String counter = String.format("%d/%d", current, total);
        String line = label("Validating") + "  " + bar + "  " + counter
                + "  " + stageName + "  " + dim(shortName);
        printOverwrite(line);
    }

    void validationDone() {
        validateNanos = System.nanoTime() - startNanos - signingNanos - negotiateNanos - uploadNanos;
        String check = color ? GREEN + "✓" + RESET : "done";
        out.println(CLEAR_LINE + label("Validating") + "  " + check);
    }

    void validationFailed() {
        validateNanos = System.nanoTime() - startNanos - signingNanos - negotiateNanos - uploadNanos;
        String cross = color ? "\033[31m✗" + RESET : "FAILED";
        out.println(CLEAR_LINE + label("Validating") + "  " + cross);
    }

    void published(String releaseId, int artifactCount, long totalBytes) {
        printStage("Published", releaseId + " (" + artifactCount + " artifacts, "
                + humanSize(totalBytes) + ") in " + formatNanos(System.nanoTime() - startNanos));
        printStage("", dim("sign " + formatNanos(signingNanos)
                + "  negotiate " + formatNanos(negotiateNanos)
                + "  upload " + formatNanos(uploadNanos)
                + "  validate " + formatNanos(validateNanos)));
    }

    private static String formatNanos(long nanos) {
        double seconds = nanos / 1_000_000_000.0;
        if (seconds < 60) {
            return String.format("%.1fs", seconds);
        }
        int mins = (int) (seconds / 60);
        double secs = seconds - mins * 60;
        return String.format("%dm %.1fs", mins, secs);
    }

    private String label(String stage) {
        if (color) {
            return BOLD + CYAN + "Subway ▸" + RESET + " " + BOLD + String.format("%-13s", stage) + RESET;
        }
        return "Subway > " + String.format("%-13s", stage);
    }

    private String dim(String text) {
        if (color) {
            return DIM + text + RESET;
        }
        return text;
    }

    private void printStage(String stage, String message) {
        out.println(label(stage) + message);
    }

    private void printOverwrite(String line) {
        if (color) {
            out.print(CLEAR_LINE + truncateToTermWidth(line));
            out.flush();
        } else {
            out.println(line);
        }
    }

    private String truncateToTermWidth(String line) {
        if (termWidth <= 0) {
            return line;
        }
        int cols = termWidth;
        int visible = 0;
        boolean inEscape = false;
        int cutIndex = -1;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\033') {
                inEscape = true;
            } else if (inEscape) {
                if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                    inEscape = false;
                }
            } else {
                visible++;
                if (visible >= cols && cutIndex < 0) {
                    cutIndex = i;
                }
            }
        }
        if (cutIndex < 0) {
            return line;
        }
        return line.substring(0, cutIndex) + RESET;
    }

    private static int detectTerminalWidth() {
        String cols = System.getenv("COLUMNS");
        if (cols != null) {
            try {
                return Integer.parseInt(cols.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        try {
            Process p = new ProcessBuilder("tput", "cols")
                    .redirectErrorStream(true).start();
            String output = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();
            if (p.exitValue() == 0) {
                return Integer.parseInt(output);
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        } else if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        } else if (bytes < 1024L * 1024 * 1024) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024));
        } else {
            return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
        }
    }
}
