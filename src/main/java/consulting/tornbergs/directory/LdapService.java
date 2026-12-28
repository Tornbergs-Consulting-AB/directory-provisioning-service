// Copyright 2026 Tornbergs Consulting AB
// SPDX-License-Identifier: Apache-2.0
package consulting.tornbergs.directory;

import com.unboundid.ldap.sdk.*;
import com.unboundid.util.ssl.*;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import javax.net.ssl.SSLSocketFactory;
import java.util.Optional;


@ApplicationScoped
public class LdapService {
    private static final Logger LOG=Logger.getLogger(LdapService.class);
    @ConfigProperty(name="dps.target-name") String target;
    @ConfigProperty(name="dps.search-base") String searchBase;
    @ConfigProperty(name="dps.ldap-host") String host;
    @ConfigProperty(name="dps.ldap-port") int port;
    @ConfigProperty(name="dps.allowed-bind-dn") String allowed;
    @ConfigProperty(name="dps.truststore") Optional<String> truststore;
    @ConfigProperty(name="dps.truststore-password") Optional<String> trustPassword;
    @ConfigProperty(name="dps.connect-timeout-ms") int connectTimeout;
    @ConfigProperty(name="dps.operation-timeout-ms") int operationTimeout;
    @ConfigProperty(name="dps.max-concurrent-requests") int maxConcurrent;
    @ConfigProperty(name="dps.max-waiting-requests",defaultValue="16") int maxWaiting;
    @ConfigProperty(name="dps.capacity-wait-timeout-ms",defaultValue="1000") int capacityWait;
    @ConfigProperty(name="dps.creation-allowed-attributes",defaultValue="sAMAccountName,userPrincipalName,givenName,sn,displayName,title,department,mail,description") String creationAllowed;
    @ConfigProperty(name="dps.creation-required-attributes",defaultValue="sAMAccountName,userPrincipalName,givenName,sn") String creationRequired;
    @ConfigProperty(name="dps.creation-max-suffix",defaultValue="100") int creationMaxSuffix;
    @ConfigProperty(name="dps.account-reference-wait-ms",defaultValue="10000") int accountReferenceWait;
    @ConfigProperty(name="dps.update-allowed-attributes",defaultValue="otherTelephone,department") String updateAllowed;
    // One creation at a time per service instance, irrespective of caller credentials.
    private final java.util.concurrent.locks.ReentrantLock creationLock=new java.util.concurrent.locks.ReentrantLock();
    @ConfigProperty(name="dps.startup-validation",defaultValue="true") boolean startupValidation;
    void onStart(@jakarta.enterprise.event.Observes io.quarkus.runtime.StartupEvent event) {
        if (!startupValidation) {
            LOG.warn("Startup configuration validation is disabled.");
            return;
        }
        try {
            ConfigurationChecks.validate(target,host,port,allowed,searchBase,connectTimeout,operationTimeout,maxConcurrent);
            LdapCapacity.validate(maxConcurrent,maxWaiting,capacityWait);
            AttributeUpdates.allowedNames(updateAllowed);
            var allowedCreation=AccountCreation.configuredNames(creationAllowed);
            var requiredCreation=AccountCreation.configuredNames(creationRequired);
            if(accountReferenceWait<0 || accountReferenceWait>30000)throw new IllegalArgumentException("Invalid reference wait");
            if(creationMaxSuffix<0 || creationMaxSuffix>1000 || !allowedCreation.containsAll(requiredCreation)
                || !requiredCreation.containsAll(java.util.Set.of("samaccountname","userprincipalname")))
                throw new IllegalArgumentException("Invalid creation policy");
            var config=org.eclipse.microprofile.config.ConfigProvider.getConfig();
            if (!"disabled".equals(config.getOptionalValue("quarkus.http.insecure-requests",String.class).orElse("enabled")))
                throw new IllegalArgumentException("HTTP must be disabled");
            String keyStore=config.getOptionalValue("quarkus.http.ssl.certificate.key-store-file",String.class).orElse("");
            if (keyStore.isBlank() || !java.nio.file.Files.isReadable(java.nio.file.Path.of(keyStore)))
                throw new IllegalArgumentException("HTTPS keystore required");
            if (truststore.isEmpty() || trustPassword.isEmpty()) throw new IllegalArgumentException("LDAP truststore required");
            java.security.KeyStore trust=java.security.KeyStore.getInstance("PKCS12");
            char[] secret=trustPassword.get().toCharArray();
            try (var stream=java.nio.file.Files.newInputStream(java.nio.file.Path.of(truststore.get()))) {
                trust.load(stream,secret);
                if (trust.size()==0) throw new IllegalArgumentException("Empty LDAP truststore");
            } finally { java.util.Arrays.fill(secret,'\0'); }
            sockets();
            capacity();
            LOG.infof("LDAP capacity configured: activeLimit=%d waitingLimit=%d waitTimeoutMs=%d",maxConcurrent,maxWaiting,capacityWait);
            LOG.info("Startup configuration validated; LDAP availability is checked only by authenticated connection tests.");
        } catch (Exception e) {
            LOG.error("Startup configuration validation failed. Check target, DNs, timeouts, HTTPS keystore and LDAP truststore settings.");
            // Do not attach the cause: configuration exceptions can include sensitive values.
            throw new IllegalStateException("Invalid directory service configuration; see configuration documentation.");
        }
    }
    private volatile LdapCapacity capacity;
    private volatile SSLSocketFactory sockets;

    private synchronized LdapCapacity capacity() {
        if(capacity==null)capacity=new LdapCapacity(maxConcurrent,maxWaiting,capacityWait);
        return capacity;
    }
    private void logCapacity(String correlation,String event,String reason,long waitMs,LdapCapacity.Snapshot s) {
        if(!event.equals("rejected") && !LOG.isDebugEnabled())return;
        String format="request=%s capacity=%s reason=%s waitMs=%d active=%d waiting=%d activeLimit=%d waitingLimit=%d admittedTotal=%d completedTotal=%d fullTotal=%d timeoutTotal=%d interruptedTotal=%d admissionWaitTotalMs=%d";
        Object[] values={correlation,event,reason,waitMs,s.active(),s.waiting(),s.limit(),s.waitingLimit(),s.admitted(),s.completed(),s.full(),s.timedOut(),s.interrupted(),s.totalWaitMs()};
        if(event.equals("rejected"))LOG.warnf(format,values);else LOG.debugf(format,values);
    }
    private synchronized SSLSocketFactory sockets() throws Exception {
        if (sockets==null) {
            if (truststore.isEmpty() || trustPassword.isEmpty())
                throw new Api.Failure(503,"TLS_NOT_CONFIGURED","LDAP truststore is not configured.");
            sockets=new SSLUtil(new TrustStoreTrustManager(truststore.get(),trustPassword.get().toCharArray(),"PKCS12",true)).createSSLSocketFactory();
        }
        return sockets;
    }
    public DirectoryClient.Outcome update(Api.ProvisioningRequest request, String username, String password, String correlation) {
        return execute(request,username,password,correlation);
    }
    public void checkConnection(String username, String password, String correlation) {
        execute(null,username,password,correlation);
    }
    private DirectoryClient.Outcome execute(Api.ProvisioningRequest request, String username, String password, String correlation) {
        if (request!=null && !target.equals(request.target())) throw new Api.Failure(400,"UNKNOWN_TARGET","Unknown target.");
        try {
            if (!new DN(allowed).equals(new DN(username)))
                throw new Api.Failure(403,"BIND_PRINCIPAL_NOT_ALLOWED","Bind principal is not allowed for this target.");
        } catch (LDAPException e) { throw new Api.Failure(403,"BIND_PRINCIPAL_NOT_ALLOWED","Use the configured bind DN."); }
        LdapCapacity admission=capacity();
        LdapCapacity.Lease lease;
        long admissionStart=System.nanoTime();
        try { lease=admission.acquire(); }
        catch(LdapCapacity.Busy e) {
            logCapacity(correlation,"rejected",e.reason,(System.nanoTime()-admissionStart)/1_000_000,admission.snapshot());
            throw new Api.Failure(503,"SERVICE_BUSY","LDAP capacity unavailable within admission limits; retry later.");
        }
        String phase="connect";
        try {
            logCapacity(correlation,"admitted","AVAILABLE",lease.waitMs,admission.snapshot());
            LDAPConnectionOptions options=new LDAPConnectionOptions();
            options.setConnectTimeoutMillis(connectTimeout);
            options.setResponseTimeoutMillis(operationTimeout);
            options.setFollowReferrals(false);
            options.setSSLSocketVerifier(new HostNameSSLSocketVerifier(true));
            try (LDAPConnection connection=new LDAPConnection(sockets(), options)) {
                connection.connect(host,port);
                phase="bind";
                connection.bind(username,password);
                if (request==null) return null;
                phase="resolve";
                DirectoryClient client=new DirectoryClient();
                if(request.requestType().equals("ADD_APPLICATION_TO_USER")) {
                    phase="create-account";
                    var plan=AccountCreation.validate(request.creation(),creationAllowed,creationRequired,creationMaxSuffix);
                    if(!creationLock.tryLock())throw new Api.Failure(503,"CREATION_BUSY","Another creation is in progress; retry later.");
                    try{return AccountCreation.create(connection,plan);}
                    finally{creationLock.unlock();}
                }
                if(request.requestType().equals("MODIFY_USER_PROFILE")) {
                    phase="update-profile";
                    var result=AttributeUpdates.update(connection,request.user(),searchBase,request.modifications(),updateAllowed);
                    LOG.debugf("request=%s object=user identifierType=%s resolvedDN=%s",correlation,request.user().identifierType(),result.userDN());
                    return result;
                }
                if (ProvisioningResource.isDeletion(request.requestType())) {
                    phase="delete-account";
                    var result=client.deleteAccount(connection,request.account(),searchBase);
                    LOG.debugf("request=%s object=account identifierType=%s resolvedDN=%s",correlation,request.account().identifierType(),result.userDN());
                    return result;
                }
                String userDN=client.resolveForMembership(connection,request.user(),searchBase,request.requestType().equals("ADD_PERMISSION_TO_USER"),accountReferenceWait);
                String groupDN=client.resolve(connection,request.group(),searchBase);
                LOG.debugf("request=%s object=user identifierType=%s resolvedDN=%s",correlation,request.user().identifierType(),userDN);
                LOG.debugf("request=%s object=group identifierType=%s resolvedDN=%s",correlation,request.group().guid()!=null?"GUID":"DN",groupDN);
                phase="membership";
                return client.update(connection,userDN,groupDN,request.requestType().equals("ADD_PERMISSION_TO_USER"));
            }
        } catch (Api.Failure e) { throw e; }
        catch (LDAPException e) {
            LOG.warnf("request=%s phase=%s ldapResult=%d",correlation,phase,e.getResultCode().intValue());
            if (phase.equals("bind") && e.getResultCode()==ResultCode.INVALID_CREDENTIALS)
                throw new Api.Failure(401,"INVALID_CREDENTIALS","AD authentication failed.");
            if (e.getResultCode()==ResultCode.INSUFFICIENT_ACCESS_RIGHTS)
                throw new Api.Failure(403,"ACCESS_DENIED","AD denied the operation.");
            if (e.getResultCode()==ResultCode.NO_SUCH_OBJECT)
                throw new Api.Failure(404,"OBJECT_NOT_FOUND","Directory object was not found.");
            if (e.getResultCode()==ResultCode.CONNECT_ERROR || e.getResultCode()==ResultCode.SERVER_DOWN
                || e.getResultCode()==ResultCode.TIMEOUT || e.getResultCode()==ResultCode.UNAVAILABLE || e.getResultCode()==ResultCode.BUSY)
                throw new Api.Failure(503,"DIRECTORY_UNAVAILABLE","Directory connection or operation failed; check service logs and retry.");
            throw new Api.Failure(502,"LDAP_OPERATION_FAILED","AD rejected the operation. LDAP result code: "+e.getResultCode().intValue());
        } catch (Exception e) {
            // Do not log exception messages or request objects: they can contain sensitive data.
            LOG.errorf("request=%s phase=%s exceptionType=%s",correlation,phase,e.getClass().getSimpleName());
            throw new Api.Failure(503,"DIRECTORY_CONFIGURATION_ERROR","Directory TLS or connection configuration failed; check service configuration.");
        } finally { lease.close();logCapacity(correlation,"released","COMPLETE",lease.waitMs,admission.snapshot()); }
    }
}
