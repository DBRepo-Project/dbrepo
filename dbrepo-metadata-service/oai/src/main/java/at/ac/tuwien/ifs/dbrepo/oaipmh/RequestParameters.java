package at.ac.tuwien.ifs.dbrepo.oaipmh;

import org.apache.commons.lang3.StringUtils;

public abstract class RequestParameters {

    /** Returns the inclusive start or exclusive end of an OAI-PMH UTC day or second. */
    public static java.time.Instant datestamp(String text, boolean end) {
        if (text.length() == 10) {
            var day = java.time.LocalDate.parse(text);
            return (end ? day.plusDays(1) : day).atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
        }
        if (!text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z"))
            throw new java.time.DateTimeException("Invalid UTC datestamp");
        var instant = java.time.LocalDateTime.parse(text.substring(0, 19)).toInstant(java.time.ZoneOffset.UTC);
        return end ? instant.plusSeconds(1) : instant;
    }

    public abstract String getParametersString();

    protected void appendIfNotEmpty(StringBuilder builder, String name, String value) {
        if (StringUtils.isNotEmpty(value)) {
            builder.append(name).append("=").append("\"").append(value).append("\" ");
        }
    }

}
