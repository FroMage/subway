package util;

import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;

import io.quarkus.runtime.LaunchMode;

import jakarta.enterprise.context.ApplicationScoped;

import org.jboss.logging.Logger;

@ApplicationScoped
public class DnsVerifier {

    private static final Logger log = Logger.getLogger(DnsVerifier.class);

    private final Map<String, Set<String>> mockRecords = new ConcurrentHashMap<>();

    public boolean isMockEnabled() {
        LaunchMode mode = LaunchMode.current();
        return mode == LaunchMode.DEVELOPMENT || mode == LaunchMode.TEST;
    }

    public void addMockTxtRecord(String domain, String value) {
        mockRecords.computeIfAbsent(domain, k -> ConcurrentHashMap.newKeySet()).add(value);
    }

    public boolean hasMockTxtRecord(String domain, String token) {
        Set<String> mocked = mockRecords.get(domain);
        return mocked != null && mocked.contains("subway-verification=" + token);
    }

    public boolean verifyTxtRecord(String domain, String expectedToken) {
        String expected = "subway-verification=" + expectedToken;

        Set<String> mocked = mockRecords.get(domain);
        if (mocked != null && mocked.contains(expected)) {
            return true;
        }

        List<String> records = queryTxtRecords(domain);
        for (String record : records) {
            if (record.equals(expected)) {
                return true;
            }
        }
        return false;
    }

    List<String> queryTxtRecords(String domain) {
        List<String> results = new ArrayList<>();
        try {
            Hashtable<String, String> env = new Hashtable<>();
            env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
            DirContext ctx = new InitialDirContext(env);
            Attributes attrs = ctx.getAttributes(domain, new String[] { "TXT" });
            Attribute txt = attrs.get("TXT");
            if (txt != null) {
                NamingEnumeration<?> values = txt.getAll();
                while (values.hasMore()) {
                    String value = values.next().toString();
                    if (value.startsWith("\"") && value.endsWith("\"")) {
                        value = value.substring(1, value.length() - 1);
                    }
                    results.add(value);
                }
            }
            ctx.close();
        } catch (NamingException e) {
            log.debugf("DNS TXT lookup failed for %s: %s", domain, e.getMessage());
        }
        return results;
    }
}
