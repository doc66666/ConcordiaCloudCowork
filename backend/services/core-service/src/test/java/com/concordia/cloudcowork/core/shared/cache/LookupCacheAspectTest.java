package com.concordia.cloudcowork.core.shared.cache;

import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.workspace.mapper.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import org.junit.jupiter.api.*;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.Optional;
import java.util.HashSet;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LookupCacheAspectTest {
    LookupCache cache = mock(LookupCache.class);
    UserMapper users = mock(UserMapper.class);
    LookupDataService reader;
    @BeforeEach void setup() {
        var factory = new AspectJProxyFactory(new LookupDataServiceImpl(users,mock(WorkspaceMapper.class),mock(WorkspaceMemberMapper.class),mock(DocumentMapper.class)));
        factory.addAspect(new LookupCacheAspect(cache)); reader=factory.getProxy();
        when(cache.get(anyString(),any(),any())).thenAnswer(call -> ((Supplier<?>)call.getArgument(2)).get());
    }
    @AfterEach void clear() { TransactionSynchronizationManager.clear(); }
    @Test void externalCallUsesTypedNormalizedKey() {
        reader.userEmail(" Alice@Example.Test ");
        verify(cache).get(eq(LookupCacheKeys.userEmail("alice@example.test")),any(),any());
        verify(users).findByEmailNormalized("alice@example.test");
    }
    @Test void writeTransactionAlwaysBypassesEvenNegativeOrStaleCache() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        reader.user(3L); reader.userEmail("a@b.test");
        verifyNoInteractions(cache); verify(users).findById(3L); verify(users).findByEmailNormalized("a@b.test");
    }
    @Test void readOnlyTransactionCanUseCacheAndOriginalDatabaseFailurePropagates() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        var error = new IllegalStateException("SQL failed"); when(users.findById(3L)).thenThrow(error);
        assertSame(error,assertThrows(IllegalStateException.class,()->reader.user(3L)));
        verify(cache).get(eq(LookupCacheKeys.user(3L)),any(),any());
    }
    @Test void ttlIsUniformlySampledWithinConfiguredPositiveAndNegativeBounds() {
        var policy=new LookupCachePolicy(30,10,5,2); var positives=new HashSet<Long>();var negatives=new HashSet<Long>();
        for(int i=0;i<200;i++) {
            long p=policy.ttlMillis(false),n=policy.ttlMillis(true);
            assertTrue(p>=30000&&p<=40000); assertTrue(n>=5000&&n<=7000); positives.add(p);negatives.add(n);
        }
        assertTrue(positives.size()>1);assertTrue(negatives.size()>1);
        assertEquals(40000,policy.maxTtl().toMillis());
        assertThrows(IllegalArgumentException.class,()->new LookupCachePolicy(5,0,5,2));
        assertThrows(IllegalArgumentException.class,()->new LookupCachePolicy(30,-1,5,2));
    }
}
