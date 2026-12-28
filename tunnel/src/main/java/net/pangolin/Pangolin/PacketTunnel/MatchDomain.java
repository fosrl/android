package net.pangolin.Pangolin.PacketTunnel;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import androidx.annotation.Nullable;

/**
 * One entry of the DNS proxy's match domains. A plain entry is only an FQDN wildcard pattern.
 * An entry can also name the DNS servers (IP addresses, optionally with a port) that answer for
 * the pattern and whether to reach them through the tunnel. An entry without servers uses the
 * upstream DNS servers and the tunnel DNS setting. Matches olm's dns.MatchDomain.
 */
public class MatchDomain {
    private final String domain;
    private final List<String> servers;
    @Nullable private final Boolean tunnel;

    public MatchDomain(String domain) {
        this(domain, null, null);
    }

    public MatchDomain(String domain, @Nullable List<String> servers, @Nullable Boolean tunnel) {
        this.domain = domain;
        this.servers = servers != null
                ? Collections.unmodifiableList(new ArrayList<>(servers))
                : Collections.emptyList();
        this.tunnel = tunnel;
    }

    public String getDomain() {
        return domain;
    }

    public List<String> getServers() {
        return servers;
    }

    @Nullable
    public Boolean getTunnel() {
        return tunnel;
    }

    /** Whether the entry is only a pattern. */
    public boolean isPlain() {
        return servers.isEmpty() && tunnel == null;
    }

    /** The entry as olm reads it: a bare string when plain, otherwise an object. */
    Object toJson() throws JSONException {
        if (isPlain()) {
            return domain;
        }
        JSONObject json = new JSONObject();
        json.put("domain", domain);
        if (!servers.isEmpty()) {
            json.put("servers", new JSONArray(servers));
        }
        if (tunnel != null) {
            json.put("tunnel", tunnel.booleanValue());
        }
        return json;
    }
}
