package gr.cytech.sendium.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import gr.cytech.sendium.util.ApplicationLog;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static gr.cytech.sendium.util.ApplicationLog.field;

public class CredentialFileParser {
    private static final Logger logger = LoggerFactory.getLogger(CredentialFileParser.class);

    private static final ObjectMapper mapper = new YAMLMapper();

    public static Map<String, CredentialFileWatcher.Credential> loadAndParse(Path filePath) throws Exception {
        CredentialWrapper wrapper = mapper.readValue(filePath.toFile(), CredentialWrapper.class);

        if (wrapper == null || wrapper.credentials() == null) {
            ApplicationLog.write(logger.atWarn(), "parseCredentials", ApplicationLog.Status.ERROR,
                    field("reason", "missingCredentialList"));
            return Map.of();
        }

        return wrapper.credentials().stream()
                .filter(CredentialFileWatcher.Credential::isValid)
                .collect(Collectors.toMap(
                        CredentialFileWatcher.Credential::getLookupKey,
                        cred -> cred,
                        (existing, replacement) -> {
                            // WHY: A duplicated entry in the credentials file should not prevent the remaining accounts from loading.
                            ApplicationLog.write(logger.atWarn(), "parseCredentials", ApplicationLog.Status.SUCCESS,
                                    field("action", "replaceDuplicate"));
                            return replacement;
                        }
                ));
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CredentialWrapper(List<CredentialFileWatcher.Credential> credentials) {}
}
