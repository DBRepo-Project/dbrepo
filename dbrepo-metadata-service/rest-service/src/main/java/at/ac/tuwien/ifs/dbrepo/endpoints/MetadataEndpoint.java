package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.core.exception.IdentifierNotFoundException;
import at.ac.tuwien.ifs.dbrepo.oaipmh.OaiErrorType;
import at.ac.tuwien.ifs.dbrepo.oaipmh.OaiListIdentifiersParameters;
import at.ac.tuwien.ifs.dbrepo.oaipmh.OaiListRecordsParameters;
import at.ac.tuwien.ifs.dbrepo.oaipmh.OaiRecordParameters;
import at.ac.tuwien.ifs.dbrepo.service.MetadataService;
import io.micrometer.observation.annotation.Observed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import at.ac.tuwien.ifs.dbrepo.oaipmh.RequestParameters;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestParam;

@Slf4j
@CrossOrigin(origins = "*")
@RestController
@RequestMapping(path = "/api/v1/oai")
public class MetadataEndpoint extends RestEndpoint {

    private final MetadataService metadataService;

    @Autowired
    public MetadataEndpoint(MetadataService metadataService) {
        this.metadataService = metadataService;
    }

    @ModelAttribute
    void validateArguments(@RequestParam MultiValueMap<String, String> args) {
        String verb = args.getFirst("verb");
        Set<String> allowed = switch (verb == null ? "Identify" : verb) {
            case "Identify" -> Set.of("verb");
            case "GetRecord", "ListMetadataFormats" -> Set.of("verb", "identifier", "metadataPrefix");
            case "ListSets" -> Set.of("verb", "resumptionToken");
            case "ListRecords", "ListIdentifiers" -> Set.of("verb", "metadataPrefix", "from", "until", "set", "resumptionToken");
            default -> throw new InvalidArgument(OaiErrorType.BAD_VERB, "verb is not supported");
        };
        for (var entry : args.entrySet()) {
            String key = entry.getKey();
            if (!allowed.contains(key) || (key.equals("metadataPrefix") && "ListMetadataFormats".equals(verb)))
                throw new InvalidArgument(OaiErrorType.BAD_ARGUMENT, key + " is not supported for this verb");
            if (entry.getValue().size() != 1 || entry.getValue().getFirst().isBlank())
                throw new InvalidArgument(OaiErrorType.BAD_ARGUMENT, key + " must have one non-empty value");
        }
        if (args.containsKey("resumptionToken"))
            throw new InvalidArgument(OaiErrorType.BAD_RESUMPTION_TOKEN, "resumptionToken is not valid for this repository");
        if (args.containsKey("metadataPrefix") && !List.of("oai_dc", "oai_datacite", "datacite").contains(args.getFirst("metadataPrefix")))
            throw new InvalidArgument(OaiErrorType.CANNOT_DISSEMINATE_FORMAT, "metadataPrefix must be oai_dc, datacite or oai_datacite");
        String identifier = args.getFirst("identifier");
        if ("GetRecord".equals(verb) && identifier == null)
            throw new InvalidArgument(OaiErrorType.BAD_ARGUMENT, "identifier is required for GetRecord");
        if (identifier != null && !validIdentifier(identifier))
            throw new InvalidArgument(OaiErrorType.BAD_ARGUMENT, "identifier must be an oai: UUID or a doi: identifier");
        for (String key : List.of("from", "until")) {
            if (!args.containsKey(key)) continue;
            try {
                RequestParameters.datestamp(args.getFirst(key), false);
            } catch (java.time.DateTimeException e) {
                throw new InvalidArgument(OaiErrorType.BAD_ARGUMENT, key + " must be a UTC date or datestamp to the second");
            }
        }
        if (args.containsKey("from") && args.containsKey("until")) {
            String from = args.getFirst("from"), until = args.getFirst("until");
            if (from.length() != until.length() || from.compareTo(until) > 0)
                throw new InvalidArgument(OaiErrorType.BAD_ARGUMENT, "until must have the same precision as from and must not precede it");
        }
    }

    private static boolean validIdentifier(String identifier) {
        if (identifier.startsWith("doi:")) return identifier.length() > 4;
        if (!identifier.startsWith("oai:")) return false;
        String id = identifier.substring(4);
        try {
            return UUID.fromString(id).toString().equalsIgnoreCase(id);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static class InvalidArgument extends RuntimeException {
        final OaiErrorType code;
        InvalidArgument(OaiErrorType code, String message) {
            super(message);
            this.code = code;
        }
    }

    @ExceptionHandler(InvalidArgument.class)
    public ResponseEntity<String> invalidArgument(InvalidArgument error) {
        return ResponseEntity.badRequest().contentType(new MediaType("text", "xml", java.nio.charset.StandardCharsets.UTF_8))
                .body(metadataService.error(error.code, error.getMessage()));
    }

    @GetMapping(produces = MediaType.TEXT_XML_VALUE)
    @Parameter(name = "verb", in = ParameterIn.QUERY, examples = {
            @ExampleObject(value = "Identify"),
            @ExampleObject(value = "ListIdentifiers"),
            @ExampleObject(value = "GetRecord"),
            @ExampleObject(value = "ListMetadataFormats"),
    })
    @Observed(name = "dbrepo_oai_identify")
    @Operation(summary = "Identify repository")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "List containers",
                    content = {@Content(mediaType = "text/xml")}),
    })
    public ResponseEntity<String> identify() {
        log.debug("endpoint identify repository");
        return identifyAlt();
    }

    @GetMapping(params = "verb=Identify", produces = MediaType.TEXT_XML_VALUE)
    @Observed(name = "dbrepo_oai_identify")
    @Operation(summary = "Identify repository")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "List containers",
                    content = {@Content(mediaType = "text/xml")}),
    })
    public ResponseEntity<String> identifyAlt() {
        log.debug("endpoint identify repository, verb=Identify");
        final String xml = metadataService.identify();
        log.trace("identify repository resulted in xml {}", xml);
        return ResponseEntity.ok(xml);
    }

    @GetMapping(params = "verb=ListIdentifiers", produces = MediaType.TEXT_XML_VALUE)
    @Observed(name = "dbrepo_oai_identifiers_list")
    @Operation(summary = "List identifiers")
    public ResponseEntity<String> listIdentifiers(OaiListIdentifiersParameters parameters) {
        log.debug("endpoint list identifiers, verb=ListIdentifiers, parameters={}", parameters);
        final String xml = metadataService.listIdentifiers(parameters);
        log.trace("list identifiers resulted in xml {}", xml);
        return ResponseEntity.ok(xml);
    }

    @GetMapping(params = "verb=ListRecords", produces = MediaType.TEXT_XML_VALUE)
    @Observed(name = "dbrepo_oai_records_list")
    @Operation(summary = "List records")
    public ResponseEntity<String> listRecords(OaiListRecordsParameters parameters) {
        log.debug("endpoint list records, verb=ListRecords, parameters={}", parameters);
        final String xml = metadataService.listRecords(parameters);
        log.trace("list records resulted in xml {}", xml);
        return ResponseEntity.ok(xml);
    }

    @GetMapping(params = "verb=GetRecord", produces = MediaType.TEXT_XML_VALUE)
    @Observed(name = "dbrepo_oai_record_get")
    @Operation(summary = "Get record")
    public ResponseEntity<String> getRecord(OaiRecordParameters parameters) {
        log.debug("endpoint get record, verb=GetRecord, parameters={}", parameters);
        final List<String> supportedMetadataFormats = List.of("oai_dc", "oai_datacite", "datacite");
        if (parameters.getMetadataPrefix() != null && !supportedMetadataFormats.contains(parameters.getMetadataPrefix())) {
            log.trace("metadataPrefix does not match supported list: {}", supportedMetadataFormats);
            log.error("Failed to get record: Format {} is not supported", parameters.getMetadataPrefix());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(metadataService.error(OaiErrorType.CANNOT_DISSEMINATE_FORMAT));
        }
        log.trace("metadata prefix {} is supported", parameters.getMetadataPrefix());
        final List<String> supportedIdentifierPrefixes = List.of("doi", "oai");
        if (parameters.getIdentifier() == null) {
            log.error("Failed to get record: Identifier is empty");
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(metadataService.error(OaiErrorType.NO_RECORDS_MATCH));
        } else if (supportedIdentifierPrefixes.stream().noneMatch(identifierPrefix -> parameters.getIdentifier().startsWith(identifierPrefix))) {
            log.error("Failed to get record: Identifier does not match supported identifier prefixes {}", supportedIdentifierPrefixes);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(metadataService.error(OaiErrorType.NO_RECORDS_MATCH));
        }
        log.trace("identifier prefix of {} is supported", parameters.getIdentifier());
        try {
            final String xml = metadataService.getRecord(parameters);
            log.trace("get record resulted in xml {}", xml);
            return ResponseEntity.ok(xml);
        } catch (IdentifierNotFoundException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(metadataService.error(OaiErrorType.ID_DOES_NOT_EXIST));
        }
    }

    @GetMapping(params = "verb=ListMetadataFormats", produces = MediaType.TEXT_XML_VALUE)
    @Observed(name = "dbrepo_oai_metadataformats_list")
    @Operation(summary = "List metadata formats")
    public ResponseEntity<String> listMetadataFormats() {
        log.debug("endpoint list metadata formats, verb=ListMetadataFormats");
        final String xml = metadataService.listMetadataFormats();
        log.trace("list metadata formats resulted in xml {}", xml);
        return ResponseEntity.ok(xml);
    }

    @GetMapping(params = "verb=ListSets", produces = MediaType.TEXT_XML_VALUE)
    @Observed(name = "dbrepo_oai_sets_list")
    @Operation(summary = "List sets")
    public ResponseEntity<String> listSets() {
        log.debug("endpoint list sets, verb=ListSets");
        final String xml = metadataService.listSets();
        log.trace("list sets resulted in xml {}", xml);
        return ResponseEntity.ok(xml);
    }

}
