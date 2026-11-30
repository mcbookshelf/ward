# No player kills in a command: vanilla warns that the condition never passes
item modify entity @s weapon.mainhand {type:"set_count",count:1,condition:{type:"killed_by_player"}}
