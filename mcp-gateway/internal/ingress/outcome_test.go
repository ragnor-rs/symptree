package ingress

import (
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"testing"
)

func TestWelcome(t *testing.T) {
	data := []byte(`{"type": "Welcome", "goals": ["symptom_consultation", "appointment_booking", "service_info"]}`)

	var w Welcome
	if err := json.Unmarshal(data, &w); err != nil {
		t.Fatal(err)
	}

	if w.Type != "Welcome" {
		t.Errorf("Type got %q, want %q", w.Type, "Welcome")
	}

	if len(w.Goals) == 0 {
		t.Fatalf("Goals: cannot be empty")
	}

	want := []GoalKey{GoalSymptomConsultation, GoalAppointmentBooking, GoalServiceInfo}
	slices.Sort(want)
	got := slices.Clone(w.Goals)
	slices.Sort(got)
	if !slices.Equal(got, want) {
		t.Errorf("Goals: got %v, want %v (any order)", w.Goals, want)
	}
}

func TestWelcomeFixture(t *testing.T) {
	path := filepath.Join("..", "..", "..", "contracts", "ingress", "outcomes", "Welcome.json")
	data, err := os.ReadFile(path)

	if err != nil {
		t.Fatal(err)
	}

	var envelope OutcomeEnvelope
	if err := json.Unmarshal(data, &envelope); err != nil {
		t.Fatal(err)
	}

	if envelope.Lang != "ru" {
		t.Errorf("Lang: got %q, want %q", envelope.Lang, "ru")
	}

	if len(envelope.Outcomes) != 1 {
		t.Fatalf("len(Outcomes): got %d, want 1", len(envelope.Outcomes))
	}

	if envelope.Outcomes[0].Type != "Welcome" {
		t.Errorf("envelope.Outcomes[0].Type: got %q, want %q", envelope.Outcomes[0].Type, "Welcome")
	}
}
