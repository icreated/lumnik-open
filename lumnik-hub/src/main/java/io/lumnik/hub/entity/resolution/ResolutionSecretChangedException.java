package io.lumnik.hub.entity.resolution;

/** The hub runs with another secret than the one its resolved rows were matched with (#2884): nothing is resolved. */
public class ResolutionSecretChangedException extends RuntimeException {
  ResolutionSecretChangedException() {
    super(ResolutionSecretWitness.SENTENCE);
  }
}
