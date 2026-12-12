Feature: Foreman — force (isaac-5zm9)
  `isaac foreman force <machine> <id> <state>` sets an instance's state
  when the record is wrong: the machine was mistaken, or the work was
  finished outside it. It needs no transition and runs no actions (not the
  old state's exit, not the new state's entry): it corrects the record and
  does no work. The change is kept in the instance's history as "forced",
  so it never reads as a transition, with --reason's text when one is
  given. It is published like a transition, with the event "forced", so
  `foreman watch` and /foreman/stream see it. A state the machine does not
  have is refused, and the instance stays put.

  Background:
    Given an Isaac root at "target/test-state"
    And default Grover setup
    And the isaac file "config/machines/lighthouse-watch.edn" exists with:
      """
      {:initial :dark
       :actions {:strike-match {:type :log :message "match struck"}
                 :light-lamp   {:type :log :message "lamp lit"}
                 :trim-wick    {:type :log :message "wick trimmed"}}
       :states {:dark {:exit  [:strike-match]}
                :lit  {:entry [:trim-wick]}}
       :transitions [{:start :dark :event :dusk :end :lit :actions [:light-lamp]}
                     {:start :lit  :event :dawn :end :dark}
                     {:start :lit  :event :storm :end :wrecked}]}
      """

  @wip
  Scenario: force sets a state no transition leads to, and status says it was forced
    Given the current time is "2026-03-01T18:00:00"
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run with "foreman force lighthouse-watch beacon-7 wrecked"
    Then the stdout contains "beacon-7: dark -> wrecked (forced)"
    And the exit code is 0
    When isaac is run with "foreman status lighthouse-watch beacon-7"
    Then the stdout matches:
      | pattern                                      |
      | beacon-7\s+wrecked\s+since 2026-03-01T18:00 |
      | forced: dark -> wrecked                      |

  @wip
  Scenario: force runs no actions
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run with "foreman force lighthouse-watch beacon-7 lit"
    Then the stdout contains "beacon-7: dark -> lit (forced)"
    And the stdout does not contain "match struck"
    And the stdout does not contain "lamp lit"
    And the stdout does not contain "wick trimmed"

  @wip
  Scenario: a forced instance takes its new state's transitions
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run with "foreman force lighthouse-watch beacon-7 lit"
    And isaac is run with "foreman signal lighthouse-watch beacon-7 dawn"
    Then the stdout contains "beacon-7: lit -> dark (dawn)"
    And the exit code is 0

  @wip
  Scenario: --reason is kept in the history
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run with "foreman force lighthouse-watch beacon-7 wrecked --reason 'the rocks took her in the night'"
    Then the stdout contains "beacon-7: dark -> wrecked (forced) - the rocks took her in the night"
    When isaac is run with "foreman status lighthouse-watch beacon-7"
    Then the stdout matches:
      | pattern                                                    |
      | forced: dark -> wrecked.*the rocks took her in the night |

  @wip
  Scenario: a watcher sees a forced change
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run in the background with "foreman watch lighthouse-watch beacon-7"
    Then the stdout eventually contains "beacon-7: dark"
    When isaac is run with "foreman force lighthouse-watch beacon-7 wrecked"
    Then the stdout eventually contains "beacon-7: dark -> wrecked (forced)"

  @wip
  Scenario: a state the machine does not have is refused, and the instance stays put
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run with "foreman force lighthouse-watch beacon-7 sunk"
    Then the stderr contains "unknown state: sunk"
    And the stderr matches:
      | pattern               |
      | (?s)dark.*lit.*wrecked |
    And the exit code is 1
    When isaac is run with "foreman status lighthouse-watch beacon-7"
    Then the stdout matches:
      | pattern          |
      | beacon-7\s+dark |

  @wip
  Scenario: an unknown machine or instance is refused
    When isaac is run with "foreman force no-such-machine beacon-7 lit"
    Then the stderr contains "unknown machine: no-such-machine"
    And the exit code is 1
    When isaac is run with "foreman force lighthouse-watch ghost-9 lit"
    Then the stderr contains "unknown instance: ghost-9"
    And the exit code is 1

  @wip
  Scenario: foreman help lists force
    When isaac is run with "foreman --help"
    Then the stdout contains "force"
    And the stdout contains "Set an instance's state when the record is wrong"
