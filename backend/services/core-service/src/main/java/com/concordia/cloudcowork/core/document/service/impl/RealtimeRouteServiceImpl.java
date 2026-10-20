package com.concordia.cloudcowork.core.document.service.impl;

import com.concordia.cloudcowork.core.document.exception.WsTicketUnavailableException;
import com.concordia.cloudcowork.core.document.service.RealtimeRouteService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;

/** 只为新连接选择入口，不承担文档所有权；所有节点继续共享日志并独立消费。 */
@Service
public class RealtimeRouteServiceImpl implements RealtimeRouteService {
    public static final String PUBLIC_URL_METADATA="realtime-public-url";
    private final ObjectProvider<DiscoveryClient> discovery;
    private final String mode;
    private final String fixedUrl;
    private final String serviceId;

    public RealtimeRouteServiceImpl(ObjectProvider<DiscoveryClient> discovery,
            @Value("${app.realtime.routing-mode:soft-affinity}") String mode,
            @Value("${app.realtime.public-url:ws://127.0.0.1:8082/realtime}") String fixedUrl,
            @Value("${app.realtime.service-id:collaboration-service}") String serviceId) {
        if(!List.of("fixed","spread","soft-affinity").contains(mode))
            throw new IllegalArgumentException("Realtime routing-mode must be fixed, spread or soft-affinity");
        validatePublicUrl(fixedUrl);
        this.discovery=discovery;this.mode=mode;this.fixedUrl=fixedUrl;this.serviceId=serviceId;
    }
    @Override public String selectEndpoint(long documentId,List<String> failedEndpoints) {
        List<String> excluded=failedEndpoints==null?List.of():failedEndpoints;
        if("fixed".equals(mode)) return fixedUrl; // 保留现有行为，也可指向外部 LB。
        var urls=new TreeSet<String>(); // 注册中心返回顺序不能影响映射，同一公网入口去重。
        try {
            var client=discovery.getIfAvailable();
            if(client==null) throw new WsTicketUnavailableException();
            for(var instance:client.getInstances(serviceId)) {
                if(!"true".equals(instance.getMetadata().get("realtime-enabled"))) continue;
                String url=instance.getMetadata().get(PUBLIC_URL_METADATA);
                if(url==null || url.isBlank() || excluded.contains(url)) continue;
                try { validatePublicUrl(url);urls.add(url); }
                catch(IllegalArgumentException ignored) { /* 不发布内网 HTTP 端口或非法入口。 */ }
            }
        } catch(RuntimeException e) { throw new WsTicketUnavailableException(); }
        if(urls.isEmpty()) throw new WsTicketUnavailableException();
        var candidates=List.copyOf(urls);
        if("spread".equals(mode)) return candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
        // Rendezvous hashing：增删实例只改变受影响的文档映射，不需要 Redis slot/leader 表。
        String selected=candidates.getFirst();
        long highest=score(documentId,selected);
        for(String url:candidates) {
            long score=score(documentId,url);
            if(Long.compareUnsigned(score,highest)>0) { selected=url;highest=score; }
        }
        return selected;
    }
    private static long score(long id,String endpoint) {
        try {
            return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                    .digest((id+"\n"+endpoint).getBytes(StandardCharsets.UTF_8))).getLong();
        } catch(NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 required",e); }
    }
    public static void validatePublicUrl(String value) {
        URI uri=URI.create(value);
        boolean local="127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost())
                || "[::1]".equals(uri.getHost()) || "::1".equals(uri.getHost());
        if(value.length()>512 || uri.getHost()==null || uri.getRawUserInfo()!=null || uri.getRawQuery()!=null
                || uri.getRawFragment()!=null || uri.getRawPath().isEmpty()
                || !("wss".equals(uri.getScheme()) || ("ws".equals(uri.getScheme()) && local)))
            throw new IllegalArgumentException("Realtime endpoint must be wss (or local ws), with a path and no credentials/query/fragment");
    }
}
