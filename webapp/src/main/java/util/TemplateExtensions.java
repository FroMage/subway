package util;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import io.quarkus.qute.TemplateExtension;

@TemplateExtension
public class TemplateExtensions {

    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("MMM d, yyyy 'at' h:mm a");

    static String format(LocalDateTime dateTime) {
        return dateTime.format(FORMATTER);
    }
}
