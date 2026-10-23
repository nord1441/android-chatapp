package uk.nordtek.characterchat.data

/** Test double for [SecretStore]; usable from any unit test. */
class InMemorySecretStore : SecretStore {
    private val map = mutableMapOf<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
    override fun putDurable(key: String, value: String) = put(key, value)
    override fun removeDurable(key: String) = remove(key)
}
