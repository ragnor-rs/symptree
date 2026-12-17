package ingress

import (
	"encoding/json"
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
