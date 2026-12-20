# Condition coverage fixture: gated short-circuits its second term, blocked tests false
assert predicate ward:coverage/gated
assert not predicate ward:coverage/blocked
# Rolling the table evaluates its number provider, its slot source and the condition of its entry
loot spawn ~ ~1 ~ loot ward:coverage/drops
