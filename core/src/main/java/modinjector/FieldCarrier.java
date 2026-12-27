package modinjector;

/** An object of the game with its own place for new fields, see {@link FieldCarriers}. */
public interface FieldCarrier {

	/** null - no new field has been used yet. */
	Object injector$getValues();

	void injector$setValues(Object values);
}
