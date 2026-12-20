package top.lsfstudio.quic.ordering;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfFrameRefTest {
    @Test
    void packsAndUnpacksEveryStreamAndBoundarySequence() {
        for (StreamType type : StreamType.values()) {
            for (long sequence : new long[]{1L, 42L, LsfFrameRef.MAX_DEPENDENCY_SEQUENCE}) {
                LsfFrameRef ref = new LsfFrameRef(type, sequence);
                long dependency = ref.dependencyId();
                assertTrue(dependency >= 1L && dependency <= LsfFrameRef.MAX_SEQUENCE);
                assertEquals(ref, LsfFrameRef.fromDependency(dependency));
                assertEquals(dependency, LsfFrameRef.encodeDependency(type, sequence));
            }
        }
        assertTrue(LsfFrameRef.isEncodableDependencyTarget(1L));
        assertTrue(LsfFrameRef.isEncodableDependencyTarget(LsfFrameRef.MAX_DEPENDENCY_SEQUENCE));
        assertFalse(LsfFrameRef.isEncodableDependencyTarget(0L));
        assertFalse(LsfFrameRef.isEncodableDependencyTarget(LsfFrameRef.MAX_DEPENDENCY_SEQUENCE + 1L));
    }

    @Test
    void rejectsTargetsThatCannotFit29BitsAndMalformedDependencies() {
        LsfFrameRef high = new LsfFrameRef(StreamType.BULK, LsfFrameRef.MAX_DEPENDENCY_SEQUENCE + 1L);
        assertThrows(IllegalArgumentException.class, high::dependencyId);
        assertThrows(IllegalArgumentException.class, () -> LsfFrameRef.encodeDependency(StreamType.BULK, 0L));
        assertThrows(IllegalArgumentException.class, () -> new LsfFrameRef(StreamType.BULK, 0L));
        assertThrows(IllegalArgumentException.class, () -> new LsfFrameRef(StreamType.BULK, LsfFrameRef.MAX_SEQUENCE + 1L));
        assertThrows(IllegalArgumentException.class, () -> LsfFrameRef.fromDependency(0L));
        assertThrows(IllegalArgumentException.class, () -> LsfFrameRef.fromDependency(1L << 29)); // seq=0
        assertThrows(IllegalArgumentException.class, () -> LsfFrameRef.fromDependency(5L << 29 | 1L)); // ordinal 5
        assertThrows(IllegalArgumentException.class, () -> LsfFrameRef.fromDependency(1L << 32));
        assertThrows(NullPointerException.class, () -> new LsfFrameRef(null, 1L));
    }
}
