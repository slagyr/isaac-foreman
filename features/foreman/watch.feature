Feature: Foreman — watch (isaac-2f6o)
  `isaac foreman watch <machine> [<id>]` follows a machine's transitions
  live from the CLI: each live instance's current state first, then one
  line per transition as it happens, in the arrow form `foreman signal`
  prints. A transition that carries a reason (a stalled turn's reply)
  appends it after " - ". It reads the same bus as /foreman/stream, so it
  needs only the CLI's own access (`isaac remote <name> -- foreman watch …`).
  --json prints the stream's event shapes, one per line. --until exits 0
  once the watched instance is in one of the listed states.

  Background:
    Given an Isaac root at "target/test-state"
    And default Grover setup
    And the isaac file "config/machines/lighthouse-watch.edn" exists with:
      """
      {:initial :dark
       :transitions [{:start :dark :event :dusk :end :lit}
                     {:start :lit  :event :dawn :end :dark}]}
      """

  @wip
  Scenario: watch prints each instance's state, then each transition as it happens
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run in the background with "foreman watch lighthouse-watch"
    Then the stdout eventually contains "beacon-7: dark"
    When isaac is run with "foreman signal lighthouse-watch beacon-7 dusk"
    Then the stdout eventually contains "beacon-7: dark -> lit (dusk)"
    When isaac is run with "foreman signal lighthouse-watch beacon-7 dawn"
    Then the stdout eventually contains "beacon-7: lit -> dark (dawn)"

  @wip
  Scenario: an instance id narrows the watch to that instance
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run with "foreman start lighthouse-watch beacon-9"
    And isaac is run in the background with "foreman watch lighthouse-watch beacon-9"
    Then the stdout eventually contains "beacon-9: dark"
    When isaac is run with "foreman signal lighthouse-watch beacon-7 dusk"
    And isaac is run with "foreman signal lighthouse-watch beacon-9 dusk"
    Then the stdout eventually contains "beacon-9: dark -> lit (dusk)"
    And the stdout does not contain "beacon-7"

  @wip
  Scenario: a stalled turn's transition shows its reason
    Given the isaac EDN file "config/crew/bartholomew.edn" exists with:
      | path  | value  |
      | model | grover |
    And the following sessions exist:
      | name      | crew        |
      | lamp-room | bartholomew |
    And the isaac file "config/machines/lamp-tending.edn" exists with:
      """
      {:initial :dark
       :actions {:tend-lamp {:type        :turn
                             :frequencies {:session "lamp-room"}
                             :output      :event
                             :prompt      "Tend the lamp at {{instance}}."}}
       :transitions [{:start :dark    :event :dusk    :end :tending  :actions [:tend-lamp]}
                     {:start :tending :event :lit     :end :lit}
                     {:start :tending :event :spilled :end :stranded}]}
      """
    And the following model responses are queued:
      | type | content                                  | model |
      | text | No luck.\nevent: spilled the oil is gone | echo  |
    When isaac is run with "foreman start lamp-tending beacon-7"
    And isaac is run in the background with "foreman watch lamp-tending beacon-7"
    Then the stdout eventually contains "beacon-7: dark"
    When isaac is run with "foreman signal lamp-tending beacon-7 dusk"
    Then the stdout eventually contains "beacon-7: tending -> stranded (spilled) - the oil is gone"

  @wip
  Scenario: --until exits once the instance reaches a listed state
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run in the background with "foreman watch lighthouse-watch beacon-7 --until lit"
    Then the stdout eventually contains "beacon-7: dark"
    When isaac is run with "foreman signal lighthouse-watch beacon-7 dusk"
    Then the background run exits with 0
    And the stdout contains "beacon-7: dark -> lit (dusk)"

  @wip
  Scenario: --until exits at once when the instance is already in a listed state
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run with "foreman watch lighthouse-watch beacon-7 --until dark,lit"
    Then the stdout contains "beacon-7: dark"
    And the exit code is 0

  @wip
  Scenario: --until needs an instance id
    When isaac is run with "foreman watch lighthouse-watch --until lit"
    Then the stderr contains "Usage: isaac foreman watch <machine> <id> --until"
    And the exit code is 1

  @wip
  Scenario: --json prints the stream's event shapes, one per line
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run in the background with "foreman watch lighthouse-watch beacon-7 --json --until lit"
    Then the stdout eventually contains "beacon-7"
    When isaac is run with "foreman signal lighthouse-watch beacon-7 dusk --id tide-42"
    Then the background run exits with 0
    And the stdout matches:
      | pattern                                                                                          |
      | (?m)^(?=.*"type":"state")(?=.*"instance":"beacon-7")(?=.*"state":"dark")\{.*\}$                  |
      | (?m)^(?=.*"type":"transition")(?=.*"id":"tide-42")(?=.*"from":"dark")(?=.*"to":"lit")\{.*\}$     |

  @wip
  Scenario: an unknown machine or instance is refused
    When isaac is run with "foreman watch no-such-machine"
    Then the stderr contains "unknown machine: no-such-machine"
    And the exit code is 1
    When isaac is run with "foreman watch lighthouse-watch ghost-9"
    Then the stderr contains "unknown instance: ghost-9"
    And the exit code is 1

  @wip
  Scenario: foreman help lists watch
    When isaac is run with "foreman --help"
    Then the stdout contains "watch"
    And the stdout contains "Follow transitions live"
